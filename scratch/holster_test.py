"""Tune the tool-holster pickup and return sequences, one step at a time.

Steps (run --start M through --step N, inclusive):

    1  move to the 'holster' joint preset, then close the gripper fully (1.0)
    2  detect ArUco marker MARKER_ID; popup shows the marker center and the estimated
       attachment point (marker center + ATTACH_OFFSET_TOOL)
    3  move the tool to the attachment point, keeping the current orientation
    4  descend APPROACH_DIST in base_link z, keeping the current orientation (IK move)
    5  open the gripper by GRIPPER_OPEN_BY
    6  straight-line move by NUDGE (base_link dx, dy, dz), keeping the orientation
    7  descend RETREAT_DIST in base_link z (negative = up), keeping the orientation (IK move)
    8  move to the 'user' joint preset
    9  move to the 'holster' joint preset (start of the return; tool in the gripper)
   10  detect ArUco marker MARKER_ID; popup shows the marker center and the estimated
       detach point (marker center + DETACH_OFFSET_TOOL)
   11  move the tool to the detach point, keeping the current orientation
   12  close the gripper by GRIPPER_OPEN_BY (undoes step 5)

    python scratch/holster_test.py --step 2              # holster pose + detect, nothing else
    python scratch/holster_test.py --step 4              # ... through the first descend
    python scratch/holster_test.py --step 8              # pickup only
    python scratch/holster_test.py --start 9             # return only (tool already held)
    python scratch/holster_test.py --start 9 --step 10   # return: holster, detect
    python scratch/holster_test.py                       # full sequence

--start must be a step that doesn't depend on an earlier detection (1, 2, 8-10).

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
MARKER_ID = 1                  # DICT_4X4_50 id on the tool holder
START_PRESET = 'holster'       # steps 1 and 9, preset name in config.yaml
END_PRESET = 'user'            # step 8

# attachment point = marker center + this offset, in meters, in the tool frame at the
# holster preset: (tool x, tool y, tool z), +z = along the gripper
ATTACH_OFFSET_TOOL = (0.005, -0.0625, -0.02)

APPROACH_DIST = 0.06          # step 4, m descended in base_link z (+ = down), orientation kept (IK)
GRIPPER_OPEN_BY = 0.3         # step 5, subtracted from the current gripper position (0 open .. 1 closed)
                               # step 12, added back
NUDGE = (0.0, 0.025, 0.01)      # step 6, m (dx, dy, dz) in base_link, one straight-line move
RETREAT_DIST = -0.18           # step 7, m descended in base_link z (- = up), orientation kept (IK)

# return sequence, same conventions as above
DETACH_OFFSET_TOOL = (0.005, -0.045, -0.007)   # step 10, detach point = marker center + this (tool frame)
# ----------------------------------------------------------------------------

PICS = '/home/mcrr-lab/kinova-gemini-2/scratch/pics'
NUM_STEPS = 12
START_OK = (1, 2, 8, 9, 10)   # steps that don't need an earlier detection


def check(res, label):
    print(f'  {label}: {res.status} {res.message}'.rstrip())
    return res.ok


def project(p, K):
    """Camera-frame point -> integer pixel."""
    fx, fy, cx, cy = K
    return int(round(fx * p[0] / p[2] + cx)), int(round(fy * p[1] / p[2] + cy))


def show_detection(snap, corners, marker_cam, attach_cam, label, no_popup):
    """Draw marker + target point, save the image, and wait for a key. False = abort."""
    out = cv2.cvtColor(snap.rgb, cv2.COLOR_RGB2BGR)
    cv2.aruco.drawDetectedMarkers(out, [corners.reshape(1, 4, 2)], np.array([[MARKER_ID]]))

    m_px = project(marker_cam, snap.K)
    a_px = project(attach_cam, snap.K)
    cv2.line(out, m_px, a_px, (255, 255, 255), 1)
    cv2.circle(out, m_px, 5, (0, 0, 255), -1)
    cv2.circle(out, a_px, 5, (0, 255, 0), -1)
    cv2.putText(out, 'marker', (m_px[0] + 8, m_px[1] - 8), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 0, 255), 1)
    cv2.putText(out, label, (a_px[0] + 8, a_px[1] + 16), cv2.FONT_HERSHEY_SIMPLEX, 0.5, (0, 255, 0), 1)
    cv2.putText(out, 'any key: continue   q/esc: abort', (10, out.shape[0] - 10),
                cv2.FONT_HERSHEY_SIMPLEX, 0.5, (255, 255, 255), 1)

    path = f'{PICS}/holster_{label}_{int(time.time())}.jpg'
    cv2.imwrite(path, out)
    print(f'  image: {path}')

    if no_popup:
        return True
    win = 'holster_test: detection'
    cv2.imshow(win, out)
    key = cv2.waitKey(0) & 0xFF
    cv2.destroyWindow(win)
    cv2.waitKey(1)
    return key not in (ord('q'), 27)


def tool_offset_base(pose, offset_tool):
    """(x, y, z) offset in the current tool frame -> base_link vector."""
    return Rotation.from_euler('xyz', pose[3:], degrees=True).as_matrix() @ np.array(offset_tool)


async def detect_target(robot, camera, offset_tool, label, no_popup):
    """Detect the marker and return the target point (marker + offset) in base_link, or None."""
    snap = await camera.fresh_snapshot()
    corners, found = detect(snap.rgb, MARKER_ID)
    if corners is None:
        print(f'  marker {MARKER_ID} not found (saw ids {found})')
        return None
    marker_cam = depth_center(corners, snap)
    if marker_cam is None:
        print('  marker found but no valid depth on it')
        return None
    offset_base = tool_offset_base(robot.current_pose(), offset_tool)
    marker_base = to_base(marker_cam, snap)
    target_base = marker_base + offset_base
    # back into the camera frame, for the popup only
    T = snap.T_base_proj
    target_cam = T[:3, :3].T @ (target_base - T[:3, 3])
    print(f'  marker  cam {fmt(marker_cam)}  base {fmt(marker_base)}')
    print(f'  {label:<7} cam {fmt(target_cam)}  base {fmt(target_base)}  (offset {fmt(offset_tool)})')
    if not show_detection(snap, corners, marker_cam, target_cam, label, no_popup):
        print('  aborted')
        return None
    return target_base


async def point_move(robot, target, label):
    """move_to_pose to target (base_link), keeping the current orientation."""
    pose = robot.current_pose()
    print(f'  {label} point: {fmt(target)}  theta {fmt(pose[3:])}')
    print(f'  current tool {fmt(pose[:3])}  delta {fmt(target - pose[:3])}')
    if not check(await robot.move_to_pose(*target, *pose[3:]), 'move_to_pose'):
        return False
    print(f'  reached {fmt(robot.current_pose()[:3])}')
    return True


async def descend(robot, dist, ik=False):
    """dist down in base_link z (negative = up), keeping the current orientation. Straight
    line by default; ik=True goes through IK and a joint-space move (move_to_pose)."""
    pose = robot.current_pose()
    target = np.array(pose[:3]) - np.array([0.0, 0.0, dist])
    print(f'  descend {dist * 100:+.1f} cm: {fmt(pose[:3])} -> {fmt(target)}')
    if ik:
        res, label = await robot.move_to_pose(*target, *pose[3:]), 'move_to_pose'
    else:
        res, label = await robot.move_linear(0.0, 0.0, -dist), 'move_linear'
    if not check(res, label):
        return False
    print(f'  reached {fmt(robot.current_pose()[:3])}')
    return True


async def nudge(robot, offset):
    """Straight-line move by offset (dx, dy, dz) in base_link, keeping the current orientation."""
    pose = robot.current_pose()
    print(f'  nudge {fmt(offset)}: {fmt(pose[:3])} -> {fmt(np.array(pose[:3]) + np.array(offset))}')
    if not check(await robot.move_linear(*offset), 'move_linear'):
        return False
    print(f'  reached {fmt(robot.current_pose()[:3])}')
    return True


async def gripper_by(robot, delta):
    """Move the gripper by delta (0 open .. 1 closed), clamped."""
    current = float(robot._state.gripper_position)
    target = min(1.0, max(0.0, current + delta))
    print(f'  {current:.3f} -> {target:.3f}')
    return check(await robot.command_gripper(target), 'command_gripper')


async def run(robot, camera, args):
    found = {}   # base_link target points from steps 2 ('attach') and 10 ('detach')

    async def detect_into(key, offset, label):
        found[key] = await detect_target(robot, camera, offset, label, args.no_popup)
        return found[key] is not None

    async def preset_and_close():
        if not check(await robot.move_to_preset(START_PRESET), 'move_to_joints'):
            return False
        return check(await robot.command_gripper(1.0), 'command_gripper (fully closed)')

    steps = {
        1: (f'move to preset {START_PRESET!r}, close the gripper fully',
            preset_and_close, None),
        2: (f'detect marker {MARKER_ID}',
            lambda: detect_into('attach', ATTACH_OFFSET_TOOL, 'attach'), None),
        3: ('move to attachment point',
            lambda: point_move(robot, found['attach'], 'attach'), None),
        4: (f'descend {APPROACH_DIST:.3f} m in base z (IK)',
            lambda: descend(robot, APPROACH_DIST, ik=True), None),
        5: (f'open gripper by {GRIPPER_OPEN_BY:.2f}',
            lambda: gripper_by(robot, -GRIPPER_OPEN_BY), None),
        6: (f'nudge {fmt(NUDGE)} m in base',
            lambda: nudge(robot, NUDGE), None),
        7: (f'descend {RETREAT_DIST:+.3f} m in base z (IK)',
            lambda: descend(robot, RETREAT_DIST, ik=True), None),
        8: (f'move to preset {END_PRESET!r}',
            lambda: robot.move_to_preset(END_PRESET), 'move_to_joints'),
        9: (f'move to preset {START_PRESET!r}',
            lambda: robot.move_to_preset(START_PRESET), 'move_to_joints'),
        10: (f'detect marker {MARKER_ID}',
             lambda: detect_into('detach', DETACH_OFFSET_TOOL, 'detach'), None),
        11: ('move to detach point',
             lambda: point_move(robot, found['detach'], 'detach'), None),
        12: (f'close gripper by {GRIPPER_OPEN_BY:.2f}',
             lambda: gripper_by(robot, GRIPPER_OPEN_BY), None),
    }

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
    node = Node('holster_test')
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
        asyncio.run(run(robot, camera, args))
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
