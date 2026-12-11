"""Attach and detach physical tools from the holster.

The holster sits in front of the arm at the `holster` joint preset. Each slot carries an
ArUco marker (DICT_4X4_50); `config.yaml`'s `tools:` block, which the operator maintains
by hand, gives each tool's marker id and length. Every slot shares the offsets below.

Target points are `marker center + offset`, the offset given in the tool frame at the
`holster` preset: (tool x, tool y, tool z), +z along the gripper.

attach:
    1  move to the `holster` preset, close the gripper fully
    2  detect the slot's marker; target = marker center + ATTACH_OFFSET_TOOL
    3  move to the target point, keeping the current orientation (IK)
    4  descend APPROACH_DIST in base z (IK)
    5  open the gripper by GRIPPER_OPEN_BY (grips the tool)
    6  straight-line move by NUDGE in base (dx, dy, dz)
    7  lift by -RETREAT_DIST in base z (IK); the arm stays here

detach:
    1  move to the `holster` preset
    2  detect the slot's marker; target = marker center + DETACH_OFFSET_TOOL
    3  move to the target point, keeping the current orientation (IK); seats the tool
    4  close the gripper by GRIPPER_OPEN_BY (releases the tool)
    5  move to the `home` preset

The numbers below were tuned on hardware with `scratch/holster_test.py`; its steps 1-7
are `attach` and its steps 9-12 are `detach` (detach's move home is not in the test).

The sequence is tuned against the bare-gripper TCP. After an attach the TCP moves to the
tool tip (its `length` in `tools:`), so every later move refers to the tip; detach puts
the TCP back on the bare gripper before it starts.
"""

from __future__ import annotations

from typing import TYPE_CHECKING

import numpy as np
from scipy.spatial.transform import Rotation

from gemini_agent.perception import aruco

from . import skill
from .motion import _error, _result

if TYPE_CHECKING:
    from . import SkillContext

# ---------------------------------------------------------------- TUNING ----
HOLSTER_PRESET = 'holster'     # preset the holster is visible from, in config.yaml
HOME_PRESET = 'home'           # detach finishes here

# target point = marker center + this offset, in meters, in the tool frame at the holster
# preset: (tool x, tool y, tool z), +z = along the gripper
ATTACH_OFFSET_TOOL = (0.007, -0.0625, -0.02)
DETACH_OFFSET_TOOL = (0.0085, -0.045, -0.0065)

APPROACH_DIST = 0.06           # m descended in base z onto the tool (+ = down), IK move
NUDGE = (0.0, 0.025, 0.01)     # m (dx, dy, dz) in base after gripping, one straight-line move
RETREAT_DIST = -0.18           # m descended in base z to lift out (- = up), IK move

GRIPPER_START = 1.0            # attach closes the gripper fully first (0 open .. 1 closed)
GRIPPER_OPEN_BY = 0.3          # subtracted from the gripper position to attach (grip),
                               # added back to detach (release)

DETECT_TIMEOUT = 4.0           # s to wait for a camera frame taken since the arm parked
# ----------------------------------------------------------------------------

# what the gripper is currently holding, by holster name; None = nothing (or unknown,
# e.g. right after a restart)
_attached: str | None = None


def holster_names(cfg: dict) -> list:
    """Tool names from config.yaml's `tools:` block, in config order."""
    return [str(name) for name in (cfg.get('tools') or {})]


def _tool(cfg: dict, name: str):
    """A tool's `tools:` entry ({'marker': id, 'length': m}) by case-insensitive name, or None."""
    wanted = name.strip().lower()
    for tool_name, entry in (cfg.get('tools') or {}).items():
        if str(tool_name).strip().lower() == wanted:
            return entry
    return None


def tool_length(cfg: dict, name: str) -> float:
    """How far a holster tool extends the TCP along tool +Z, in meters. Defaults to 0,
    i.e. the TCP stays on the bare gripper."""
    entry = _tool(cfg, name)
    return float(entry.get('length', 0.0)) if entry else 0.0


def _marker_id(cfg: dict, name: str):
    """Marker id of a holster tool's slot, or None."""
    entry = _tool(cfg, name)
    return int(entry['marker']) if entry else None


async def _find_slot(ctx: 'SkillContext', action: str, name: str, marker_id: int, offset_tool):
    """Steps 1-2 after the preset: detect the slot's marker and return
    (target point in base, None), or (None, error result)."""
    parked = ctx.camera.now()   # the camera does not move again until the next move
    # any frame taken since the arm parked will do: TF is resolved at the frame's own stamp
    try:
        snapshot = await ctx.camera.fresh_snapshot(after=parked, timeout=DETECT_TIMEOUT)
    except TimeoutError as e:
        return None, _error(ctx.robot, f'no camera frame at the holster: {e}')
    found = aruco.locate(snapshot, marker_id)
    ctx.emit('holster', {'action': action, 'tool': name, 'marker_id': marker_id,
                         'found': found['found'], 'image_id': snapshot.image_id})
    if not found['found']:
        return None, _error(ctx.robot,
                            f'{found["reason"]} at the holster (markers seen: {found["seen"]}); '
                            f'{name!r} is marker {marker_id}')
    pose = ctx.robot.current_pose()
    if pose is None:
        return None, _error(ctx.robot, 'no robot state yet')
    R_tool = Rotation.from_euler('xyz', pose[3:], degrees=True).as_matrix()
    return found['point_base'] + R_tool @ np.array(offset_tool), None


async def _move_keep_orientation(robot, point):
    """IK move to a base-frame point, keeping the current orientation."""
    pose = robot.current_pose()
    return await robot.move_to_pose(*point, *pose[3:])


async def _descend_ik(robot, dist: float):
    """IK move dist down in base z (negative = up), keeping the current orientation."""
    pose = robot.current_pose()
    return await robot.move_to_pose(pose[0], pose[1], pose[2] - dist, *pose[3:])


async def _gripper_by(robot, delta: float):
    """Move the gripper by delta (0 open .. 1 closed), clamped."""
    current = robot.gripper_position()
    return await robot.command_gripper(min(1.0, max(0.0, current + delta)))


@skill(
    name='attach',
    description=('Pick up a physical tool from the holster and attach it to the gripper. Give the '
                 'tool name as it appears on the holster. The arm moves to the holster, finds the '
                 "tool's slot, grips it, and lifts it out; it stays just above the holster "
                 'afterwards. Nothing else needs to be done first. Detach the current tool before '
                 'attaching another one.'),
    parameters={
        'type': 'object',
        'properties': {
            'name': {'type': 'string', 'description': 'holster tool name', 'enum': []},
        },
        'required': ['name'],
    },
)
async def attach(ctx: 'SkillContext', name: str) -> dict:
    global _attached

    marker_id = _marker_id(ctx.cfg, name)
    if marker_id is None:
        known = ', '.join(holster_names(ctx.cfg)) or '(the holster is empty)'
        return _error(ctx.robot, f'{name!r} is not on the holster; available: {known}')
    if _attached is not None:
        return _error(ctx.robot, f'{_attached!r} is already attached; detach it first')
    if ctx.robot.current_pose() is None:
        return _error(ctx.robot, 'no robot state yet')

    # the offsets were tuned against the bare-gripper TCP
    res = await ctx.robot.set_tool_length(0.0)
    if not res.ok:
        return _result(res, ctx.robot, step='reset the TCP to the bare gripper')

    # 1. the holster, from a fully closed gripper
    res = await ctx.robot.move_to_preset(HOLSTER_PRESET)
    if not res.ok:
        return _result(res, ctx.robot, step='move to holster preset')
    res = await ctx.robot.command_gripper(GRIPPER_START)
    if not res.ok:
        return _result(res, ctx.robot, step='close the gripper before approaching')

    # 2. the slot
    target, err = await _find_slot(ctx, 'attach', name, marker_id, ATTACH_OFFSET_TOOL)
    if err is not None:
        return err

    # 3. to the attachment point
    res = await _move_keep_orientation(ctx.robot, target)
    if not res.ok:
        return _result(res, ctx.robot, step='move to the attachment point')

    # 4. down onto the tool
    res = await _descend_ik(ctx.robot, APPROACH_DIST)
    if not res.ok:
        return _result(res, ctx.robot, step='descend onto the tool')

    # 5. grip it (the gripper opens inside the tool)
    res = await _gripper_by(ctx.robot, -GRIPPER_OPEN_BY)
    if not res.ok:
        return _result(res, ctx.robot, step='grip the tool')
    _attached = name   # the tool is in hand from here on, even if a later step fails

    # 6. free it from the slot
    res = await ctx.robot.move_linear(*NUDGE)
    if not res.ok:
        result = _result(res, ctx.robot, step='nudge the tool free of the slot')
        result['attached'] = _attached
        return result

    # 7. lift it out
    res = await _descend_ik(ctx.robot, RETREAT_DIST)
    if not res.ok:
        result = _result(res, ctx.robot, step='lift the tool out of the holster')
        result['attached'] = _attached
        return result

    result = _result(res, ctx.robot, tool=name, marker_id=marker_id)
    res = await ctx.robot.set_tool_length(tool_length(ctx.cfg, name))
    if not res.ok:
        result = _result(res, ctx.robot, step='set the TCP to the tool tip')
    result['attached'] = _attached
    return result


@skill(
    name='detach',
    description=('Return the physical tool currently held by the gripper to its holster slot. '
                 'Give the same tool name that was attached. The arm moves to the holster, finds '
                 'the slot, seats the tool, releases it, and returns to the home position.'),
    parameters={
        'type': 'object',
        'properties': {
            'name': {'type': 'string', 'description': 'holster tool name', 'enum': []},
        },
        'required': ['name'],
    },
)
async def detach(ctx: 'SkillContext', name: str) -> dict:
    global _attached

    marker_id = _marker_id(ctx.cfg, name)
    if marker_id is None:
        known = ', '.join(holster_names(ctx.cfg)) or '(the holster is empty)'
        return _error(ctx.robot, f'{name!r} is not on the holster; available: {known}')
    # an unknown state (None) is not an error: the tool may have been attached before this
    # process started, e.g. by hand or by a separate skill_cli call
    if _attached is not None and _attached != name:
        return _error(ctx.robot, f'{_attached!r} is attached, not {name!r}')

    # the offsets were tuned against the bare-gripper TCP
    res = await ctx.robot.set_tool_length(0.0)
    if not res.ok:
        return _result(res, ctx.robot, step='reset the TCP to the bare gripper')

    # 1. the holster
    res = await ctx.robot.move_to_preset(HOLSTER_PRESET)
    if not res.ok:
        return _result(res, ctx.robot, step='move to holster preset')

    # 2. the slot
    target, err = await _find_slot(ctx, 'detach', name, marker_id, DETACH_OFFSET_TOOL)
    if err is not None:
        err['attached'] = _attached
        return err

    # 3. seat the tool
    res = await _move_keep_orientation(ctx.robot, target)
    if not res.ok:
        result = _result(res, ctx.robot, step='seat the tool in its slot')
        result['attached'] = _attached
        return result

    # 4. release it
    res = await _gripper_by(ctx.robot, GRIPPER_OPEN_BY)
    if not res.ok:
        result = _result(res, ctx.robot, step='release the tool')
        result['attached'] = _attached
        return result
    _attached = None   # the tool is in its slot and released

    # 5. home
    res = await ctx.robot.move_to_preset(HOME_PRESET)
    if not res.ok:
        result = _result(res, ctx.robot, step='move to the home preset')
    else:
        result = _result(res, ctx.robot, tool=name, marker_id=marker_id)
    result['attached'] = _attached
    return result
