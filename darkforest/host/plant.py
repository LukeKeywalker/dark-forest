"""Create Canvas workspaces and conversations through an explicit host integration."""

from pathlib import PurePosixPath
from urllib.parse import urlencode
from uuid import UUID


def text(value, limit):
    if (not isinstance(value, str) or not 0 < len(value) <= limit
            or any(ord(char) < 32 or ord(char) == 127 for char in value)):
        raise ValueError('Invalid text field.')
    return value


def folder(value):
    value = text(value, 4096)
    path = PurePosixPath(value)
    if not path.is_absolute() or '..' in path.parts:
        raise ValueError('Provide an absolute workspace path.')
    return value


def workspaces(response):
    return [{'path': item['path'], 'name': item.get('name') or item['path']}
            for item in response['workspaces']]


def plant(api, request):
    action = request.get('action')
    if action == 'choices' and set(request) == {'action'}:
        spaces = api.request('GET', '/api/workspaces')
        agents = api.request('GET', '/api/agent-profiles')
        return {'workspaces': workspaces(spaces), 'active_workspace_path': spaces.get('active_workspace_path'),
                'profiles': [{'id': item['id'], 'name': item['name']} for item in agents['profiles']],
                'active_agent_profile_id': agents.get('active_agent_profile_id')}
    if action == 'create_workspace' and set(request) == {'action', 'path'}:
        path = folder(request['path'])
        api.request('POST', '/api/file/create_directory?' + urlencode({'path': path}))
        result = api.request('POST', '/api/workspaces', {'workspaces': [
            {'id': path, 'path': path, 'name': PurePosixPath(path).name or path}]})
        return {'workspaces': workspaces(result)}
    if action == 'create_conversation' and set(request) == {'action', 'conversation_id', 'workspace', 'profile'}:
        cid = text(request['conversation_id'], 36)
        if str(UUID(cid)) != cid:
            raise ValueError('Invalid conversation ID.')
        path = folder(request['workspace'])
        profile = text(request['profile'], 256)
        if path not in {item['path'] for item in api.request('GET', '/api/workspaces')['workspaces']}:
            raise ValueError('Select a registered workspace.')
        if profile not in {item['id'] for item in api.request('GET', '/api/agent-profiles')['profiles']}:
            raise ValueError('Select a registered profile.')
        result = api.request('POST', '/api/conversations', {'conversation_id': cid,
            'workspace': {'kind': 'LocalWorkspace', 'working_dir': path}, 'agent_profile_id': profile})
        if result.get('id') != cid:
            raise ValueError('Unexpected conversation ID from Canvas.')
        return {'id': cid}
    raise ValueError('Invalid Plant request.')
