"""Hand the user a drink and put it back.

The cup sits in a 3D-printed mount with an ArUco marker (DICT_4X4_50, MARKER_ID) on its face.
The gripper grips the mount by opening inside it.

attach_drink:
    1  move to START_PRESET and find the marker center from depth
    2  close the gripper to a known opening
    3  move to the approach point (marker center + APPROACH_OFFSET) with a level tool: the
       preset's heading is kept, tool z is flattened onto the base XY plane and tool y is
       vertical, so the tool ZX plane is parallel to the ground
    4  move straight APPROACH_DIST into the mount
    5  open the gripper by GRIPPER_OPEN_BY (grips the mount)
    6  lift LIFT_Z; the joint angles here are remembered for detach_drink
    7  move to DRINK_PRESET, in front of the user

detach_drink (numbered as in the test script; its step 8 is the user drinking):
    9  move back to the remembered lifted joint angles
   10  lower LIFT_Z (cup back on the table)
   11  close the gripper by GRIPPER_OPEN_BY (releases the mount)
   12  move straight back RETRACT_DIST
   13  move to START_PRESET

The numbers below were tuned on hardware with `scratch/drink_test.py` (its steps 1-7 are
attach_drink and 9-13 are detach_drink); copy retuned values over by hand. The sequence is
tuned against the bare-gripper TCP.
"""

from __future__ import annotations

from typing import TYPE_CHECKING

import numpy as np
from scipy.spatial.transform import Rotation

from gemini_agent.perception import aruco

from . import holster, skill
from .motion import _error, _result

if TYPE_CHECKING:
    from . import SkillContext

# ---------------------------------------------------------------- TUNING ----
MARKER_ID = 4                  # DICT_4X4_50 id on the cup mount
START_PRESET = 'home'          # start/end preset; the cup is detected from here
DRINK_PRESET = 'drink'         # preset the user drinks at

# approach point = marker center + this offset, in meters, relative to the level tool:
#   (forward along tool z, left, up = base +z)
APPROACH_OFFSET = (0.0, 0.0, 0.0409)

APPROACH_DIST = 0.076          # m along the tool axis into the mount
GRIPPER_CLOSE = 0.97           # absolute gripper position before approaching (0 open .. 1 closed)
GRIPPER_OPEN_BY = 0.25         # opened by this to grip the mount, closed by it to release
LIFT_Z = 0.15                  # m lifted off (and lowered back onto) the table
RETRACT_DIST = 0.09            # m backed out of the mount along the tool axis
DETECT_TIMEOUT = 4.0           # s to wait for a camera frame taken since the arm parked
# ----------------------------------------------------------------------------

# joint angles at the top of the lift, set by attach_drink and used by detach_drink;
# None = no drink held (or unknown, e.g. right after a restart)
_lifted: list | None = None


def _level_orientation(pose):
    """The tool orientation of `pose` made level: tool z flattened onto the base XY plane
    (pitch removed, heading kept) and tool y vertical, with +y up or down whichever is
    closer to the current roll. -> 3x3 rotation (columns = tool x/y/z in base) or None
    if tool z points (nearly) straight up or down."""
    R_cur = Rotation.from_euler('xyz', pose[3:], degrees=True)
    z = R_cur.as_matrix()[:, 2].copy()
    z[2] = 0.0
    n = np.linalg.norm(z)
    if n < 1e-3:
        return None
    z /= n
    candidates = []
    for y in (np.array([0.0, 0.0, 1.0]), np.array([0.0, 0.0, -1.0])):
        R = Rotation.from_matrix(np.column_stack([np.cross(y, z), y, z]))
        candidates.append(((R * R_cur.inv()).magnitude(), R))
    return min(candidates, key=lambda c: c[0])[1].as_matrix()


def _approach_target(R_level, center_base):
    """Marker center + APPROACH_OFFSET (forward, left, up) in the level tool's heading."""
    forward = R_level[:, 2]
    up = np.array([0.0, 0.0, 1.0])
    left = np.cross(up, forward)
    f, l, u = APPROACH_OFFSET
    return center_base + f * forward + l * left + u * up


async def _lift(robot, dz: float):
    """Move dz in base_link z, keeping the current orientation."""
    pose = robot.current_pose()
    return await robot.move_to_pose(pose[0], pose[1], pose[2] + dz, *pose[3:])


async def _gripper_by(robot, delta: float):
    """Move the gripper by delta (0 open .. 1 closed), clamped."""
    current = float(robot.gripper_position())
    return await robot.command_gripper(min(1.0, max(0.0, current + delta)))


@skill(
    name='attach_drink',
    description=('Pick up the user\'s drink from the table and hold it in front of the user so they '
                 'can drink. Handles everything: finds the cup, grips it, lifts it and brings it to '
                 'the user. Afterwards the arm holds still with the cup; detach_drink must be called '
                 'next to put the cup back.'),
    parameters={'type': 'object', 'properties': {}, 'required': []},
)
async def attach_drink(ctx: 'SkillContext') -> dict:
    global _lifted

    if ctx.robot.current_pose() is None:
        return _error(ctx.robot, 'no robot state yet')
    if holster._attached is not None:
        return _error(ctx.robot, f'{holster._attached!r} is attached; detach it first')
    res = await ctx.robot.set_tool_length(0.0)   # tuned against the bare gripper
    if not res.ok:
        return _result(res, ctx.robot, step='reset the TCP to the bare gripper')

    # 1. find the cup from the start preset
    res = await ctx.robot.move_to_preset(START_PRESET)
    if not res.ok:
        return _result(res, ctx.robot, step='move to the start preset')
    parked = ctx.camera.now()
    try:
        snapshot = await ctx.camera.fresh_snapshot(after=parked, timeout=DETECT_TIMEOUT)
    except TimeoutError as e:
        return _error(ctx.robot, f'no camera frame at the start preset: {e}')
    found = aruco.locate(snapshot, MARKER_ID)
    ctx.emit('drink', {'action': 'attach', 'marker_id': MARKER_ID, 'found': found['found'],
                       'image_id': snapshot.image_id})
    if not found['found']:
        return _error(ctx.robot, f'cup not found: {found["reason"]} (markers seen: {found["seen"]})')

    R_level = _level_orientation(ctx.robot.current_pose())
    if R_level is None:
        return _error(ctx.robot, f'the gripper points straight up/down at {START_PRESET!r}; '
                                 'no heading to approach the cup with')
    target = _approach_target(R_level, found['point_base'])
    theta = Rotation.from_matrix(R_level).as_euler('xyz', degrees=True)

    # 2. known gripper opening
    res = await ctx.robot.command_gripper(GRIPPER_CLOSE)
    if not res.ok:
        return _result(res, ctx.robot, step='close the gripper before approaching')

    # 3. level approach point
    res = await ctx.robot.move_to_pose(*target, *theta)
    if not res.ok:
        return _result(res, ctx.robot, step='move to the approach point')

    # 4. into the mount
    res = await ctx.robot.move_straight(APPROACH_DIST)
    if not res.ok:
        return _result(res, ctx.robot, step='move into the cup mount')

    # 5. grip it
    res = await _gripper_by(ctx.robot, -GRIPPER_OPEN_BY)
    if not res.ok:
        return _result(res, ctx.robot, step='grip the cup mount')

    # 6. lift, and remember where for detach_drink
    res = await _lift(ctx.robot, LIFT_Z)
    if not res.ok:
        return _result(res, ctx.robot, step='lift the cup')
    _lifted = ctx.robot.joint_angles()

    # 7. to the user
    res = await ctx.robot.move_to_preset(DRINK_PRESET)
    if not res.ok:
        return _result(res, ctx.robot, step='bring the cup to the user')

    return _result(res, ctx.robot, drink='held')


@skill(
    name='detach_drink',
    description=('Put the user\'s drink back on the table where it was picked up, release it and '
                 'return the arm to its home position. Always call this after attach_drink. When '
                 'it finishes, the gripper is free again.'),
    parameters={'type': 'object', 'properties': {}, 'required': []},
)
async def detach_drink(ctx: 'SkillContext') -> dict:
    global _lifted

    if _lifted is None:
        return _error(ctx.robot, 'no lifted pose remembered: attach_drink has not lifted a cup '
                                 'in this session')

    # 9. back above the spot the cup came from
    res = await ctx.robot.move_to_joints(_lifted)
    if not res.ok:
        return _result(res, ctx.robot, step='move back above the table spot')

    # 10. set it down
    res = await _lift(ctx.robot, -LIFT_Z)
    if not res.ok:
        return _result(res, ctx.robot, step='lower the cup onto the table')

    # 11. release the mount
    res = await _gripper_by(ctx.robot, GRIPPER_OPEN_BY)
    if not res.ok:
        return _result(res, ctx.robot, step='release the cup mount')

    # 12. out of the mount
    res = await ctx.robot.move_straight(-RETRACT_DIST)
    if not res.ok:
        return _result(res, ctx.robot, step='back out of the cup mount')
    _lifted = None   # the cup is on the table and released

    # 13. home
    res = await ctx.robot.move_to_preset(START_PRESET)
    if not res.ok:
        return _result(res, ctx.robot, step='move to the start preset')

    return _result(res, ctx.robot, drink='returned')
