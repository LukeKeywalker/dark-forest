"""M9 isolated source overlay for Agent Server and SDK 1.69.0.

Pure transformation of four explicitly named source strings. Never reads or
writes an installation, imports the server, or starts it. In an isolated build
also provide df_creation.py, df_native.py and df_ownership.py as sibling
agent_server modules, plus the operator's df_provision.bind(config). A missing
provider is a startup error. The normal server is NOT an M9 fallback.
"""


def replace(src, old, new):
    if src.count(old) != 1:
        raise ValueError('incompatible source')
    return src.replace(old, new, 1)


def api(src):
    # Do not instantiate the module-global default app on import. The only
    # entry is an explicit factory with the isolated verifier and binding.
    src = replace(src, '# Create the default app instance\napi = create_app()',
                  '# M9: no implicit default application')
    # Install LAST so every API (including SDK websockets, extensions, catalog
    # and direct writes) is covered by the same default-deny path allowlist.
    return replace(src, '    _add_exception_handlers(app)\n\n    return app', '''    _add_exception_handlers(app)
    from openhands.agent_server import df_native, df_provision
    df_native.install(app, config, df_provision.bind(config))
    return app''')


def router(src):
    # The legacy sender parameter looks up another conversation before sending.
    return replace(src, '    content = list(request.content)\n    sender: str | None = None', '''    from openhands.agent_server.df_native import check, require_action
    require_action(conversation_id, 'events')
    check(request.sender_conversation_id is None and request.role == 'user')
    check(bool(request.content) and all(isinstance(part, TextContent) for part in request.content))
    content = list(request.content)
    sender: str | None = None''')


def events(src):
    # M9 uses a pre-provisioned disposable workspace, never repository
    # discovery, implicit checkout or repository initialization.
    src = replace(src, '''        await asyncio.to_thread(
            self._prepare_workspace_dir, Path(workspace.working_dir)
        )''', '''        if not Path(workspace.working_dir).is_dir():
            raise PermissionError('workspace unavailable')''')
    # asyncio Tasks capture context; raw run_in_executor does NOT. Bind the
    # original request, never the currently running conversation's owner.
    src = replace(src, 'return await loop.run_in_executor(self._state_executor, fn, *args)',
                  '''from contextvars import copy_context
        return await loop.run_in_executor(self._state_executor, copy_context().run, fn, *args)''')
    src = replace(src, 'self._run_executor, conversation.run',
                  'self._run_executor, __import__("contextvars").copy_context().run, conversation.run')
    src = replace(src, '        # A normal user message supersedes any active /goal loop in this', '''        from openhands.agent_server.df_native import check, require_action
        require_action(self.stored.id, 'events')
        check(sender is None and not _from_goal_loop and not keep_goal_loop)
        # A normal user message supersedes any active /goal loop in this''')
    src = replace(src, '        request_generation = self._explicit_interrupt_generation\n\n        # Use lock', '''        from openhands.agent_server.df_native import require_action
        require_action(self.stored.id, 'events', 'run')
        request_generation = self._explicit_interrupt_generation

        # Use lock''')
    for signature,op in [('pause(self)', 'pause'),('interrupt(self, *, internal_acp_rerun: bool = False)', 'interrupt')]:
        original = '    async def '+signature+':'
        src = replace(src,original,original+f'''
        from openhands.agent_server.df_native import require_action
        require_action(self.stored.id, '{op}')''')
    # Do not let a rejected action change the generation of an unrelated run.
    # The SDK increments the pause counter under the state lock; publish the
    # service-level interruption only after the guarded SDK call succeeded.
    src = replace(src, '''            self._explicit_interrupt_generation += 1
            self._rerun_requested = False
            self._acp_internal_rerun_requested = False
            await self.run_state_op(self._conversation.pause)''', '''            await self.run_state_op(self._conversation.pause)
            self._explicit_interrupt_generation += 1
            self._rerun_requested = False
            self._acp_internal_rerun_requested = False''')
    src = replace(src, '''            if not internal_acp_rerun:
                self._explicit_interrupt_generation += 1
                self._rerun_requested = False
                self._acp_internal_rerun_requested = False
            self._conversation.interrupt()''', '''            self._conversation.interrupt()
            if not internal_acp_rerun:
                self._explicit_interrupt_generation += 1
                self._rerun_requested = False
                self._acp_internal_rerun_requested = False''')
    # An unauthorized delayed start must not publish a spurious agent error.
    src = replace(src, '''                except Exception as exc:
                    # Log the traceback as plain text''', '''                except PermissionError:
                    return
                except Exception as exc:
                    # Log the traceback as plain text''')
    return src + '\nDF_M9_PATCH = 1\n'


def sdk(src):
    # Never place an unbound tuple/pending flag into an inbox to be drained
    # later under *another* user's execution. Busy sends and pauses are refused.
    src = replace(src, '            lambda: self._inbox.append((message, sender)),',
                  '            lambda: _df_refuse_park(),')
    src = replace(src, '        if self._park_or_lock_state(self._request_pause_at_step_end):',
                  '        if self._park_or_lock_state(_df_refuse_park):')
    src = replace(src, '''    def _append_user_message(self, message: Message, sender: str | None) -> None:
        with self._state:''', '''    def _append_user_message(self, message: Message, sender: str | None) -> None:
        from openhands.agent_server.df_native import effect
        with self._state, effect(self.id, 'append'):''')
    src = replace(src, '''            self._pause_requests += 1
            self._pause_now()''', '''            from openhands.agent_server.df_native import effect
            with effect(self.id, 'pause'):
                self._pause_requests += 1
                self._pause_now()''')
    src = replace(src, '''        token = self._cancel_token
        if token is not None:
            token.cancel()

        task = self._arun_task''', '''        from openhands.agent_server.df_native import effect
        with effect(self.id, 'interrupt'):
            token = self._cancel_token
            if token is not None:
                token.cancel()

        task = self._arun_task''')
    src = replace(src, '            loop.call_soon_threadsafe(task.cancel)', '''            def checked_cancel():
                with effect(self.id, 'cancel'):
                    if task is self._arun_task and not task.done():
                        task.cancel()
            loop.call_soon_threadsafe(checked_cancel)''')
    # Run/resume must revalidate AFTER slot waits and agent initialization.
    src = replace(src, '    def _start_running(self, pause_requests_at_call: int) -> bool:', '''    def _start_running(self, pause_requests_at_call: int) -> bool:
        from openhands.agent_server.df_native import effect
        with effect(self.id, 'run'):
            return self._df_start_running(pause_requests_at_call)

    def _df_start_running(self, pause_requests_at_call: int) -> bool:''')
    return src + '''
DF_M9_PATCH = 1

def _df_refuse_park():
    raise PermissionError('M9: busy, command not queued')
'''


TRANSFORMS = {'agent_server/api.py': api, 'agent_server/event_router.py': router,
              'agent_server/event_service.py': events,
              'sdk/conversation/impl/local_conversation.py': sdk}
