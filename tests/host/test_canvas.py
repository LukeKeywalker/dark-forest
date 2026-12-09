import http.client
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch
from uuid import uuid4

from darkforest.host import explain_canvas
from darkforest.host.canvas import CanvasAPI, CanvasError
from darkforest.host.manage_canvas import dispatch


class CanvasHostTests(unittest.TestCase):
    def test_api_origin_and_redirect_handling(self):
        api = CanvasAPI('https://canvas.example.org', 'unused')
        self.assertIs(api.connection_type, http.client.HTTPSConnection)
        self.assertIs(CanvasAPI('http://[::1]:8000', 'unused').connection_type, http.client.HTTPConnection)
        for origin in ('http://canvas.example.org', 'https://user@example.org', 'https://example.org/api',
                       'https://example.org?token=example', 'https://example.org#alternate', 'file:///path'):
            with self.subTest(origin=origin), self.assertRaises(ValueError):
                CanvasAPI(origin, 'unused')
        with tempfile.TemporaryDirectory() as directory:
            api.key_file = Path(directory) / 'key'
            api.key_file.write_text('fixture')
            api.connection_type = Mock()
            api.connection_type.return_value.getresponse.return_value.status = 302
            with self.assertRaises(CanvasError):
                api.request('GET', '/api/workspaces')
            self.assertEqual(api.connection_type.call_count, 1)

    @patch.dict(os.environ, {}, clear=True)
    def test_archive_delete_and_disabled_features(self):
        api = Mock()
        cid = str(uuid4())
        api.request.side_effect = [{'id': cid, 'tags': {'label': 'example'}}, {}, None]
        self.assertTrue(dispatch(api, {'action': 'archive', 'conversation': cid})['ok'])
        self.assertEqual(api.request.call_args, call('PATCH', '/api/conversations/' + cid,
                                                    {'tags': {'label': 'example', 'archived': 'true'}}))
        self.assertTrue(dispatch(api, {'action': 'delete', 'conversation': cid})['ok'])
        api.reset_mock()
        self.assertFalse(dispatch(api, {'action': 'plant', 'request': {'action': 'choices'}})['ok'])
        self.assertEqual(dispatch(api, {'action': 'explain'})['status'], 'failed')
        self.assertEqual(dispatch(api, {'action': 'command_quote'})['status'], 'failed')
        api.request.assert_not_called()

    @patch.dict(os.environ, {'DARKFOREST_ENABLE_PLANT': '1'}, clear=True)
    def test_plant_choices_and_creation(self):
        api = Mock()
        spaces = {'workspaces': [{'name': 'Demo', 'path': '/demo', 'internal': True}],
                  'active_workspace_path': '/demo'}
        profiles = {'profiles': [{'id': 'demo', 'name': 'Demo', 'credentials': 'private'}],
                    'active_agent_profile_id': 'demo'}
        def plant(request):
            return dispatch(api, {'action': 'plant', 'request': request})

        api.request.side_effect = [spaces, profiles]
        result = plant({'action': 'choices'})['result']
        self.assertEqual(result['workspaces'], [{'name': 'Demo', 'path': '/demo'}])
        self.assertEqual(result['profiles'], [{'id': 'demo', 'name': 'Demo'}])
        api.request.side_effect = [{}, spaces]
        self.assertEqual(plant({'action': 'create_workspace', 'path': '/demo'})['result']['workspaces'],
                         result['workspaces'])
        self.assertIn(call('POST', '/api/file/create_directory?path=%2Fdemo'), api.request.call_args_list)
        cid = str(uuid4())
        request = {'action': 'create_conversation', 'workspace': '/demo', 'profile': 'demo', 'conversation_id': cid}
        api.request.side_effect = [spaces, profiles, {'id': cid}]
        self.assertEqual(plant(request), {'ok': True, 'result': {'id': cid}})
        self.assertEqual(api.request.call_args.args[2], {'conversation_id': cid, 'agent_profile_id': 'demo',
                                                        'workspace': {'kind': 'LocalWorkspace', 'working_dir': '/demo'}})
        api.request.side_effect = [spaces]
        self.assertEqual(plant({**request, 'workspace': '/missing'})['status'], 400)
        api.reset_mock()
        self.assertEqual(plant({'action': 'create_workspace', 'path': '../relative'})['status'], 400)
        self.assertEqual(plant({**request, 'conversation_id': 'invalid'})['status'], 400)
        api.request.assert_not_called()

    @patch.dict(os.environ, {'DARKFOREST_ENABLE_EXPLANATIONS': '1', 'DARKFOREST_EXPLAINER_MODEL': 'example/model',
                             'DARKFOREST_EXPLAINER_WORKSPACE': '/registered'}, clear=True)
    def test_explainer_uses_explicit_model_and_registered_workspace(self):
        api = Mock()
        api.request.side_effect = [{}, {'workspaces': [{'path': '/registered'}]}, {}]
        profile = {'id': 'fixture', **explain_canvas.profile_config('example/model')}
        api.profile.side_effect = [None, profile]
        self.assertEqual(explain_canvas.configure(api), profile)
        self.assertEqual(api.request.call_args_list[0], call('GET', '/api/profiles/example%2Fmodel'))
        self.assertEqual(api.request.call_args.args[2]['tools'], [])
        api.reset_mock()
        api.request.side_effect = [{}, {'workspaces': []}]
        with self.assertRaises(ValueError):
            explain_canvas.configure(api)
        api.profile.assert_not_called()
        api.request.side_effect = [{}, {'workspaces': [{'path': '/registered'}]}]
        api.profile.side_effect = [{'tools': ['another-tool']}]
        with self.assertRaises(ValueError):
            explain_canvas.configure(api)
        self.assertFalse(any(args.args[0] == 'POST' for args in api.request.call_args_list))
