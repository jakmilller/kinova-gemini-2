"""Gemini Live session: send/receive loops, skill execution, interruption."""

import asyncio

from google.genai import types


class _Reconnect(Exception):
    """The server asked us to reconnect."""

class _Reconfigure(Exception):
    """The config changed. Reload"""

class Session:
    def __init__(self, cfg, skills, ctx, publish_session_config=None):
        self.cfg = cfg
        self.publish_session_config = publish_session_config
        self.skills = skills
        self.ctx = ctx
        self.client = ctx.genai_client
        self.emit = ctx.emit

        with open(cfg['model']['system_prompt']) as f:
            self.system_prompt = f.read()

        self.instructions = asyncio.Queue()
        self.skill_task = None
        self.send_lock = asyncio.Lock()   # keeps image/text pairs from interleaving
        self.resume_handle = None
        self.interrupt_reason = ''
        self.s = None
        self._image_n = 0

        self._reconfigure = asyncio.Event()
        self._turn_open = False
        self._turn_sent = False
        self._resume = False

    # --- configuration ---

    def live_config(self) -> types.LiveConnectConfig:
        model = self.cfg['model']
        config = types.LiveConnectConfig(
            response_modalities=['TEXT'],
            system_instruction=self.system_prompt,
            tools=[types.Tool(function_declarations=[t['declaration'] for t in self.skills.values()])],
            session_resumption=types.SessionResumptionConfig(handle=self.resume_handle),
        )

        level = str(model.get('thinking_level', 'none')).lower()
        if level != 'none':
            config.thinking_config = types.ThinkingConfig(
                thinking_level=level.upper(),
                include_thoughts=bool(model.get('include_thoughts')))

        if model.get('context_compression'):
            config.context_window_compression = types.ContextWindowCompressionConfig(
                sliding_window=types.SlidingWindow())

        return config

    def _log_session_config(self, resumed: bool):
        """Record exactly what this connection was set up with (prompt, tools, model settings)."""
        if self.publish_session_config is None:
            return
        self.publish_session_config({
            'model': self.cfg['model']['name'],
            'resumed': resumed,
            'system_prompt': self.system_prompt,
            'tools': [t['declaration'] for t in self.skills.values()],
            'cfg': self.cfg,
        })

    async def reconfigure_watch_loop(self):
        await self._reconfigure.wait()
        loop = asyncio.get_running_loop()
        deadline = loop.time() + 30 #wait 30s for the robot to go idle before reconfiguring & reconnecting
        while loop.time() < deadline and (self._turn_open or (self.skill_task is not None and not self.skill_task.done())):
            await asyncio.sleep(0.1)
        raise _Reconfigure()

    def request_reconfigure(self):
        self._reconfigure.set()

    # --- main loop ---

    async def run(self):
        while True:
            self._reconfigure.clear()
            self._turn_open = False
            try:
                async with self.client.aio.live.connect(
                        model=self.cfg['model']['name'], config=self.live_config()) as s:
                    self.s = s
                    self._log_session_config(resumed=self.resume_handle is not None)
                    self.emit('session', {'status': 'connected'})
                    await self._run_connection()
            except asyncio.CancelledError:
                raise
            except _Reconfigure:
                await self.cancel_skill('updating config')
                self.emit('session', {'status': 'reconnecting', 'reason': 'config updated'})
                self._resume = True
            except _Reconnect:
                await self.cancel_skill('session lost')
            except Exception as e:
                self.emit('error', {'where': 'session', 'message': str(e)})
                await self.cancel_skill('session lost')
                if self._resume:
                    self.resume_handle = None
                    self._resume = False
                    self.emit('session', {'status': 'resume failed'})
                await asyncio.sleep(2)

    async def _run_connection(self):
        tasks = [asyncio.ensure_future(c) for c in (self.instruction_loop(), self.receive_loop(), self.reconfigure_watch_loop())]
        try:
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
        for t in done:
            if not t.cancelled() and t.exception() is not None:
                raise t.exception()

    async def instruction_loop(self):
        while True:
            text = await self.instructions.get()

            try:

                self._turn_sent = False

                await self.cancel_skill('user sent a new message during motion')

                snapshot = await self.ctx.camera.fresh_snapshot(after=self.ctx.camera.now())
                async with self.send_lock:
                    await self.send_image(snapshot.rgb, reason='user_turn')
                    sent = self._user_text(text)
                    await self.s.send_client_content(
                        turns=types.Content(role='user', parts=[types.Part(text=sent)]),
                        turn_complete=True)
                    self._turn_sent = True
                    self._turn_open = True
                # text: what the user said; sent: the full turn text the model received
                self.emit('user_text', {'text': text, 'sent': sent})

            #connection torn down by reconfig before turn goes out, save the instruction
            except asyncio.CancelledError:
                if not self._turn_sent:
                    self.instructions.put_nowait(text)
                raise

    def _user_text(self, text: str) -> str:
        state = self.ctx.robot.state()
        if 'ee_xyz' in state:
            x, y, z = state['ee_xyz']
            robot_line = f'ROBOT: ee=({x:.3f}, {y:.3f}, {z:.3f}) gripper={state["gripper"]:.2f}'
        else:
            robot_line = 'ROBOT: unknown'
        return f'USER: {text}\n{robot_line}'

    async def receive_loop(self):
        # receive() is a per-turn generator: it ends at turn_complete, so it has to be
        # re-entered for the next turn or nothing reads the socket again
        while True:
            async for msg in self.s.receive():
                await self._handle(msg)

    async def _handle(self, msg):
        self._resume = False
        if msg.tool_call:
            calls = msg.tool_call.function_calls or []
            if self.skill_task and not self.skill_task.done():
                # shouldn't happen with blocking skills
                rejected = {'ok': False, 'status': 'rejected', 'message': 'another action is running'}
                for fc in calls:
                    self.emit('skill_call', {'id': fc.id, 'name': fc.name, 'args': dict(fc.args or {})})
                    self.emit('skill_result', {'id': fc.id, 'name': fc.name, 'result': rejected})
                await self.s.send_tool_response(function_responses=[_resp(fc, rejected) for fc in calls])
            else:
                self.skill_task = asyncio.create_task(self.run_skills(calls))

        if msg.tool_call_cancellation:
            await self.cancel_skill('cancelled by model/server')

        if msg.server_content:
            content = msg.server_content
            if content.model_turn:
                for part in content.model_turn.parts or []:
                    if part.text:
                        self.emit('model_thought' if part.thought else 'model_text',
                                  {'text': part.text})
            if content.output_transcription and content.output_transcription.text:
                # this model streams its text here, not as model_turn parts
                self.emit('model_text', {'text': content.output_transcription.text})
            if content.turn_complete:
                self._turn_open = False
                self.emit('turn_complete', {})
            if content.interrupted:
                self.emit('interrupted', {})

        if msg.usage_metadata:
            self.emit('usage', msg.usage_metadata.model_dump(mode='json', exclude_none=True))

        if msg.session_resumption_update and msg.session_resumption_update.new_handle:
            self.resume_handle = msg.session_resumption_update.new_handle

        if msg.go_away:
            self.emit('session', {'status': 'go_away',
                                  'time_left': str(msg.go_away.time_left)})
            raise _Reconnect()

    # --- skills ---

    async def run_skills(self, calls):
        responses, interrupted, image = [], False, None

        for fc in calls:
            args = dict(fc.args or {})
            self.emit('skill_call', {'id': fc.id, 'name': fc.name, 'args': args})

            if interrupted:
                skipped = {'ok': False, 'status': 'skipped', 'reason': 'an earlier call was interrupted'}
                self.emit('skill_result', {'id': fc.id, 'name': fc.name, 'result': skipped})
                responses.append(_resp(fc, skipped))
                continue

            try:
                result = await self.skills[fc.name]['fn'](self.ctx, **args)
            except asyncio.CancelledError:
                interrupted = True
                result = self.ctx.robot.interrupted_result(self.interrupt_reason)
            except TypeError as e:
                result = {'ok': False, 'status': 'error', 'message': f'bad arguments: {e}',
                          'robot': self.ctx.robot.state()}
            except Exception as e:
                result = {'ok': False, 'status': 'error', 'message': str(e),
                          'robot': self.ctx.robot.state()}

            image = result.pop('_image', image)
            # log the response exactly as the model receives it
            self.emit('skill_result', {'id': fc.id, 'name': fc.name, 'result': _clean(result)})
            responses.append(_resp(fc, result))

        async with self.send_lock:
            if not interrupted:  # interrupted: the user turn sends the frame
                snapshot = await self.ctx.camera.fresh_snapshot()
                rgb = image if image is not None else snapshot.rgb
                await self.send_image(
                    rgb, reason='look_annotated' if image is not None else 'post_skill')
            await self.s.send_tool_response(function_responses=responses)
            self._turn_open = True

    async def cancel_skill(self, reason: str):
        if self.skill_task and not self.skill_task.done():
            self.interrupt_reason = reason
            self.skill_task.cancel()
            # its function response is sent before we continue
            await asyncio.gather(self.skill_task, return_exceptions=True)

    def on_stop(self):
        """From /stop. The C++ node has already halted the arm."""
        self.emit('session', {'status': 'stop requested'})
        asyncio.create_task(self.cancel_skill('stop requested'))

    # --- images ---

    async def send_image(self, rgb, reason: str):
        """The only place images go to the model, so the UI shows exactly what it saw."""
        jpeg = self.ctx.camera.encode_jpeg(rgb)
        self._image_n += 1
        image_id = f'img-{self._image_n:04d}'
        await self.s.send_realtime_input(video=types.Blob(data=jpeg, mime_type='image/jpeg'))
        self.ctx.publish_image(jpeg, image_id, reason)


def _clean(result: dict) -> dict:
    """Drop private (underscore) keys: these never reach the model."""
    return {k: v for k, v in result.items() if not k.startswith('_')}


def _resp(fc, result: dict) -> types.FunctionResponse:
    return types.FunctionResponse(id=fc.id, name=fc.name, response=_clean(result))
