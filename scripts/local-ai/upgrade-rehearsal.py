"""Offline packaged-server upgrade and rollback on a disposable database. No live mounts."""
import argparse
import contextlib
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import subprocess
import tempfile
import urllib.error
import urllib.request


def run(old, new, scratch):
    db = scratch / 'data'
    backup = scratch / 'pre-upgrade'
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        port = probe.getsockname()[1]
    addr = f'127.0.0.1:{port}'
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    @contextlib.contextmanager
    def server(exe, directory, operators=''):
        proc = subprocess.Popen([exe, '-listen', addr, '-data-dir', directory], cwd=scratch,
                                env={'HOME': str(scratch), 'FERRY_AI_OPERATOR_DEVICE_IDS': operators},
                                stderr=subprocess.PIPE, stdout=subprocess.DEVNULL, text=True)
        try:
            for line in proc.stderr:
                if line.endswith(f'listening on {addr}\n'):
                    break
            else:
                raise RuntimeError('Disposable server did not bind')
            yield
        finally:
            proc.terminate()
            proc.wait(timeout=12)
            proc.stderr.close()

    def request(path, token=None, method='GET', data=None, expect=200, content_type='application/json'):
        headers = {'Content-Type': content_type}
        if token:
            headers['Authorization'] = 'Bearer ' + token
        body = data if isinstance(data, bytes) else None if data is None else json.dumps(data).encode()
        req = urllib.request.Request('http://' + addr + '/api/v1' + path, data=body, headers=headers, method=method)
        try:
            out = http.open(req, timeout=8)
        except urllib.error.HTTPError as exc:
            out = exc
        with out:
            assert out.status == expect, (method, path, expect, out.status)
            return json.load(out) if out.headers.get_content_type() == 'application/json' else out.read()

    with server(old, db):
        claim = request('/access/join', method='POST', data={'device_name':'Backup rehearsal','password':''}, expect=201)
        user, operator_id = claim['token'], claim['device']['id']
        read, write = [request('/settings/integrations', user, 'POST', {'name':s, 'scope':s}, 201)['token'] for s in ('read', 'read_write')]
        # A pre-existing room with that name is ordinary content, never adopted as the Agent.
        name = request('/timelines', user, 'POST', {'name':'Agent'}, 201)
        scope = '/timelines/' + name['id']
        note = request(scope+'/messages/text', write, 'POST', {'text':'Pre-upgrade named text.'}, 201)
        default = request('/messages/text', write, 'POST', {'text':'Pre-upgrade Default.'}, 201)
        request(scope+'/messages/'+note['id']+'/favorite', write, 'PUT', {'favorite':True})
        data = b'--check\r\nContent-Disposition: form-data; name="file"; filename="fixture.txt"\r\nContent-Type: text/plain\r\n\r\nopaque bytes\r\n--check--\r\n'
        file = request(scope+'/messages/file', write, 'POST', data, 201, 'multipart/form-data; boundary=check')
        manifest = request(scope+'/export', read)
    shutil.copytree(db, backup)  # Clean shutdown, DB and associated file directory together.

    def preserved():
        msgs = request(scope+'/messages?after_favorite=0', read)
        assert msgs['messages'][0]['id'] == note['id'] and msgs['messages'][0]['text'] == 'Pre-upgrade named text.'
        assert msgs['favorite_changes'][0]['favorite'] is True
        assert request(scope+'/files/'+file['id'], read) == b'opaque bytes'
        assert request('/messages', read)['messages'][0]['id'] == default['id']
        assert request(scope+'/export', read) == manifest
        assert {t['scope'] for t in request('/settings/integrations', user)['tokens']} == {'read','read_write'}
        request('/messages/text', read, 'POST', {'text':'read-only denied'}, 403)

    with server(new, db, operator_id):
        preserved()
        state = request('/settings/local-ai', user)
        assert state['enabled'] is False and not state['timeline_id']
        request('/settings/local-ai', write, expect=403)
        active = request('/settings/local-ai', user, 'PUT', {'enabled':True, 'revision':state['revision']})
        assert active['timeline_id'] != name['id'] and active['timeline_name'] == 'Agent (2)'
        request('/messages/text', write, 'POST', {'text':'Legacy writer still valid.'}, 201)
    with sqlite3.connect(db / 'ferry.db') as con:
        assert con.execute('PRAGMA integrity_check').fetchone() == ('ok',)
        assert con.execute('PRAGMA foreign_key_check').fetchall() == []
    # Never run the old binary against migrated state. Run only on a separate copy of the backup.
    restore = scratch / 'restored'
    shutil.copytree(backup, restore)
    with server(old, restore):
        preserved()
        assert request('/timelines', read)['timelines'] == [{'id':'default','name':'Default'}, name]
    print('PASS — legacy tokens, named/Default contents, star, file and export manifest preserved; managed name collision isolated; clean pre-upgrade backup restored.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('old', type=Path)
    parser.add_argument('new', type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='ferry-upgrade-check-') as temp:
        run(args.old.resolve(strict=True), args.new.resolve(strict=True), Path(temp))
