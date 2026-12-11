"""Tune the drink (cup) sequence, one step at a time.

Steps (run --start M through --step N, inclusive):

    1  move to the START_PRESET joint preset, then detect ArUco marker MARKER_ID and
       find its center from depth; the approach pose is computed here (popup shows the
       marker and the approach point)
    2  close the gripper to GRIPPER_CLOSE
    3  move to the approach point (marker center + APPROACH_OFFSET) with a level tool:
       the preset's heading is kept, tool z is flattened onto the base XY plane (zero
       pitch) and tool y is vertical, so the tool ZX plane is parallel to the ground.
       The marker's orientation is not used.
    4  move straight APPROACH_DIST along the tool axis
    5  open the gripper by GRIPPER_OPEN_BY (grips the mount)
    6  move up LIFT_Z in base_link z, keeping the current orientation; the joint angles
       here are remembered for step 9
    7  move to the DRINK_PRESET joint preset
    8  wait DRINK_WAIT seconds
    9  move back to the lifted joint angles from step 6
   10  move down LIFT_Z in base_link z (cup back on the table)
   11  close the gripper by GRIPPER_OPEN_BY (releases the mount)
   12  move straight back RETRACT_DIST along the tool axis
   13  move to the START_PRESET joint preset

    python scratch/drink_test.py --step 1      # detect only (check the popup)
    python scratch/drink_test.py --step 3      # ... through the aligned approach point
    python scratch/drink_test.py               # full sequence
    python scratch/drink_test.py --start 4     # resume after step 3 (no detection needed)

--start can't be 3 (needs step 1's detection) or 9 (needs step 6's lifted pose).

All tunable numbers are in the TUNING block below.
"""

import argparse
import asyncio
import sys
import threading
import time

import cv2
import numpy as np
import rclpy
from rclpy.executors import MultiThreadedExecutor
from rclpy.node import Node
from scipy.spatial.transform import Rotation
from std_msgs.msg import Empty

from aruco import depth_center, detect, fmt, to_base
from gemini_agent.camera import Camera
from gemini_agent.config import load_config
from gemini_agent.robot import Robot

# ---------------------------------------------------------------- TUNING ----
MARKER_ID = 4                  # DICT_4X4_50 id on the cup
START_PRESET = 'home'          # steps 1 and 13: start/end preset, the cup is detected from here
DRINK_PRESET = 'drink'         # step 7, preset the user drinks at
TOOL_LENGTH = 0.0              # TCP length set before moving (0 = bare gripper tip)

# approach point = marker center + this offset, in meters, relative to the level tool:
#   (forward along tool z, left, up = base +z)
# so a negative forward value is a standoff in front of the marker.
APPROACH_OFFSET = (0.0, 0.0, 0.04)

APPROACH_DIST = 0.075           # step 4, m along the tool axis (+ = forward, into the marker)
GRIPPER_CLOSE = 0.97           # step 2, absolute gripper position (0 open .. 1 closed)
GRIPPER_OPEN_BY = 0.25         # step 5, subtracted from the current gripper position
LIFT_Z = 0.15                  # steps 6 and 10, m up (then back down) in base_link z
DRINK_WAIT = 3.0               # step 8, s held at the drink preset
RETRACT_DIST = 0.09   # step 12, m backed out along the tool axis
# ----------------------------------------------------------------------------

PICS = '/home/mcrr-lab/kinova-gemini-2/scratch/pics'
NUM_STEPS = 13
START_OK = tuple(n for n in range(1, NUM_STEPS + 1) if n not in (3, 9))  # 3, 9 need earlier steps


def check(res, label):
    print(f'  {label}: {res.status} {res.message}'.rstrip())
    return res.ok


def K_matrix(snap):
    fx, fy, cx, cy = snap.K
    return np.array([[fx, 0, cx], [0, fy, cy], [0, 0, 1]], np.float64)


def project(p, K):
    """Camera-frame point -> integer pixel."""
    uv = K @ (np.asarray(p) / p[2])
    return int(round(uv[0])), int(round(uv[1]))


def show_detection(snap, corners, target_cam, no_popup):
    """Draw the marker + approach point, save the image, wait for a key. False = abort."""
    out = cv2.cvtColor(snap.rgb, cv2.COLOR_RGB2BGR)
    K = K_matrix(snap)
    cv2.aruco.drawDetectedMarkers(out, [corners.reshape(1, 4, 2)], np.array([[MARKER_ID]]))

    m_px = tuple(int(round(c)) for c in corners.mean(axis=0))
    if target_cam[2] > 0:
        a_px = project(target_cam, K)
        cv2.line(out, m_px, a_px, (255, 255, 255), 1)
        cv2.circle(out, a_px, 5, (0, 255, 0), -1)
        cv2.putText(out, 'approach', (a_px[0] + 8, a_px[1] + 16),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 255, 0), 1)
    cv2.putText(out, 'any key: continue   q/esc: abort', (10, out.shape[0] - 10),
                cv2.FONT_HERSHEY_SIMPLEX, 0.5, (255, 255, 255), 1)

    path = f'{PICS}/drink_detect_{int(time.time())}.jpg'
    cv2.imwrite(path, out)
    print(f'  image: {path}')

    if no_popup:
        return True
    win = 'drink_test: detection'
    cv2.imshow(win, out)
    key = cv2.waitKey(0) & 0xFF
    cv2.destroyWindow(win)
    cv2.waitKey(1)
    return key not in (ord('q'), 27)


def level_orientation(pose):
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


def approach_target(R_level, center_base):
    """Marker center + APPROACH_OFFSET (forward, left, up) in the level tool's heading."""
    forward = R_level[:, 2]
    up = np.array([0.0, 0.0, 1.0])
    left = np.cross(up, forward)
    f, l, u = APPROACH_OFFSET
    return center_base + f * forward + l * left + u * up


async def detect_marker(robot, camera, cfg, no_popup):
    """Park at START_PRESET, detect the marker, and compute the approach pose.
    -> (position (3,), theta (3,) Kortex extrinsic XYZ deg) in base_link, or None."""
    print(f'  moving to preset {START_PRESET!r}')
    if not check(await robot.move_to_preset(START_PRESET), 'move_to_joints'):
        return None

    snap = await camera.fresh_snapshot()
    corners, found = detect(snap.rgb, MARKER_ID)
    if corners is None:
        print(f'  marker {MARKER_ID} not found (saw ids {found})')
        return None
    center_cam = depth_center(corners, snap)
    if center_cam is None:
        print('  marker found but no valid depth on it')
        return None
    center_base = to_base(center_cam, snap)

    pose = robot.current_pose()
    R_level = level_orientation(pose)
    if R_level is None:
        print('  tool z points straight up/down at this pose - no heading to keep')
        return None
    position = approach_target(R_level, center_base)
    theta = Rotation.from_matrix(R_level).as_euler('xyz', degrees=True)
    T_proj_base = np.linalg.inv(snap.T_base_proj)
    target_cam = (T_proj_base @ np.append(position, 1.0))[:3]

    z_cur = Rotation.from_euler('xyz', pose[3:], degrees=True).as_matrix()[:, 2]
    pitch = np.degrees(np.arcsin(np.clip(z_cur[2], -1, 1)))
    print(f'  marker  cam {fmt(center_cam)}  base {fmt(center_base)}')
    print(f'  tool z pitch at this pose {pitch:+.1f} deg (leveled to 0)')
    if not show_detection(snap, corners, target_cam, no_popup):
        print('  aborted')
        return None
    return position, theta


async def approach(robot, found):
    position, theta = found
    pose = robot.current_pose()
    print(f'  current tool {fmt(pose[:3])}  theta {fmt(pose[3:])}')
    print(f'  target  tool {fmt(position)}  theta {fmt(theta)}')
    print(f'  delta {fmt(position - np.array(pose[:3]))}')
    if not check(await robot.move_to_pose(*position, *theta), 'move_to_pose'):
        return False
    reached = robot.current_pose()
    R_now = Rotation.from_euler('xyz', reached[3:], degrees=True).as_matrix()
    y_err = np.degrees(np.arccos(np.clip(abs(R_now[2, 1]), -1, 1)))
    print(f'  reached {fmt(reached[:3])}  (error {fmt(np.array(reached[:3]) - position)})  '
          f'tool y vs vertical: {y_err:.1f} deg')
    return True


async def gripper_by(robot, delta):
    """Move the gripper by delta (0 open .. 1 closed), clamped."""
    current = float(robot.gripper_position())
    target = min(1.0, max(0.0, current + delta))
    print(f'  {current:.3f} -> {target:.3f}')
    return check(await robot.command_gripper(target), 'command_gripper')


async def lift(robot, dz):
    """Move dz in base_link z, keeping the current orientation."""
    pose = robot.current_pose()
    target = np.array(pose[:3]) + np.array([0.0, 0.0, dz])
    print(f'  {fmt(pose[:3])} -> {fmt(target)}')
    return check(await robot.move_to_pose(*target, *pose[3:]), 'move_to_pose')


async def wait(seconds):
    await asyncio.sleep(seconds)
    return True


async def run(robot, camera, cfg, args):
    found = {}

    async def detect_into():
        found['marker'] = await detect_marker(robot, camera, cfg, args.no_popup)
        return found['marker'] is not None

    async def lift_and_remember():
        if not await lift(robot, LIFT_Z):
            return False
        found['lifted'] = robot.joint_angles()
        print(f'  lifted joints {found["lifted"]}')
        return True

    async def back_to_lifted():
        print(f'  -> {found["lifted"]}')
        return check(await robot.move_to_joints(found['lifted']), 'move_to_joints')

    steps = {
        1: (f'detect marker {MARKER_ID}', detect_into, None),
        2: (f'close gripper to {GRIPPER_CLOSE:.2f}',
            lambda: robot.command_gripper(GRIPPER_CLOSE), 'command_gripper'),
        3: ('move to aligned approach point', lambda: approach(robot, found['marker']), None),
        4: (f'move straight {APPROACH_DIST:+.3f} m',
            lambda: robot.move_straight(APPROACH_DIST), 'move_straight'),
        5: (f'open gripper by {GRIPPER_OPEN_BY:.2f}',
            lambda: gripper_by(robot, -GRIPPER_OPEN_BY), None),
        6: (f'move up {LIFT_Z:+.3f} m', lift_and_remember, None),
        7: (f'move to preset {DRINK_PRESET!r}',
            lambda: robot.move_to_preset(DRINK_PRESET), 'move_to_joints'),
        8: (f'wait {DRINK_WAIT:.1f} s', lambda: wait(DRINK_WAIT), None),
        9: ('move back to the lifted pose', back_to_lifted, None),
        10: (f'move down {LIFT_Z:+.3f} m', lambda: lift(robot, -LIFT_Z), None),
        11: (f'close gripper by {GRIPPER_OPEN_BY:.2f}',
             lambda: gripper_by(robot, GRIPPER_OPEN_BY), None),
        12: (f'move straight {-RETRACT_DIST:+.3f} m',
             lambda: robot.move_straight(-RETRACT_DIST), 'move_straight'),
        13: (f'move to preset {START_PRESET!r}',
             lambda: robot.move_to_preset(START_PRESET), 'move_to_joints'),
    }

    print(f'set tool length {TOOL_LENGTH:.3f} m')
    if not check(await robot.set_tool_length(TOOL_LENGTH), 'set_tool_length'):
        return

    for n in range(args.start, args.step + 1):
        desc, fn, action = steps[n]
        print(f'[{n}] {desc}')
        res = await fn()
        ok = check(res, action) if action else res
        if not ok:
            return


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--start', type=int, default=1, choices=START_OK,
                   help='first step to run (default: 1)')
    p.add_argument('--step', type=int, default=NUM_STEPS, choices=range(1, NUM_STEPS + 1),
                   help='last step to run (default: all)')
    p.add_argument('--no-popup', action='store_true', help='save the detection image without showing it')
    args = p.parse_args()
    if args.step < args.start:
        p.error('--step must be >= --start')

    cfg = load_config()

    rclpy.init()
    node = Node('drink_test')
    executor = MultiThreadedExecutor()
    executor.add_node(node)
    spin_thread = threading.Thread(target=executor.spin, daemon=True)
    spin_thread.start()

    robot = None
    try:
        robot = Robot(node, cfg)
        camera = Camera(node, cfg)
        missing = robot.wait_for_servers(5.0)
        if missing:
            print(f'action servers not available: {missing}', file=sys.stderr)
            return
        if not robot.wait_for_state(2.0):
            print('no RobotState received - is the controller running?', file=sys.stderr)
            return
        asyncio.run(run(robot, camera, cfg, args))
    except KeyboardInterrupt:
        print('\ninterrupted - stopping arm')
        if robot is not None:
            robot._stop_pub.publish(Empty())
            time.sleep(0.2)
    finally:
        executor.shutdown()
        spin_thread.join(timeout=2.0)
        node.destroy_node()
        rclpy.shutdown()


if __name__ == '__main__':
    main()
