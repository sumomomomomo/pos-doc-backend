#!/usr/bin/env python3
"""Exercise WRO-001 against an isolated local stack with synthetic fixtures.

Set WRO001_TEST_TOKEN to the stack-test bearer token. Never use a production stack.
Creates test records and leaves them available for inspection; tear down only your
isolated Compose project afterward. Uses only Python's standard library.
"""
import concurrent.futures
import json
import io
import os
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request
import uuid
import time
import zipfile

BASE = os.environ.get('WRO001_TEST_URL', 'http://127.0.0.1:18080/api/v1').rstrip('/')
assert urllib.parse.urlparse(BASE).hostname in ('localhost', '127.0.0.1', '::1'), 'Local test stacks only'
TOKEN = os.environ['WRO001_TEST_TOKEN']
FIXTURE = Path(__file__).resolve().parents[1] / 'src/test/resources/fixtures/valid-with-lappe.zip'
ARCHIVE = FIXTURE.read_bytes()
PREFIX = 'WRO001-' + uuid.uuid4().hex[:12]


def request(method, path, body=None, headers=None, authenticated=True):
    h = {'Authorization': 'Bearer ' + TOKEN} if authenticated else {}
    h.update(headers or {})
    req = urllib.request.Request(BASE + path, data=body, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as error:
        return error.code, json.loads(error.read())


def statistics():
    status, data = request('GET', '/pos-records/statistics')
    assert status == 200, (status, data)
    assert data['totalFolders'] == data['unassignedFolders'] + sum(r['folderCount'] for r in data['byConsultant']), data
    return data


def upload(name, key=None, action='REJECT', archive=ARCHIVE):
    boundary = 'wro001-' + uuid.uuid4().hex
    payload = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="duplicateAction"\r\n\r\n{action}\r\n'
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}.zip"\r\n'
        'Content-Type: application/zip\r\n\r\n'
    ).encode() + archive + f'\r\n--{boundary}--\r\n'.encode()
    headers = {'Content-Type': 'multipart/form-data; boundary=' + boundary}
    if key:
        headers['Idempotency-Key'] = key
    return request('POST', '/pos-records', payload, headers)


def search(eref):
    status, data = request('POST', '/pos-records/search', json.dumps({'erefNumber': eref}).encode(), {'Content-Type': 'application/json'})
    assert status == 200, (status, data)
    return data


def main():
    assert request('GET', '/pos-records/statistics', authenticated=False)[0] == 401
    initial = statistics()['totalFolders']
    names = [f'{PREFIX}-{i:02}' for i in range(20)]
    keys = [str(uuid.uuid4()) for _ in names]
    results = []
    for name, key in zip(names, keys):
        status, data = upload(name, key)
        assert status == 202, (status, data)
        results.append(data)
    assert len({r['posRecordId'] for r in results}) == 20
    assert statistics()['totalFolders'] == initial + 20
    print('PASS: 20 archives accepted independently; totals reconcile')

    # Simulate a response that was lost after successful intake.
    status, replay = upload(names[0], keys[0])
    assert status == 202 and replay['posRecordId'] == results[0]['posRecordId'] and replay['jobId'] == results[0]['jobId'], (status, replay)
    assert statistics()['totalFolders'] == initial + 20
    status, changed = upload(names[1], keys[0])
    assert status == 409 and changed.get('code') == 'IDEMPOTENCY_KEY_REUSED', (status, changed)
    print('PASS: response-loss replay preserves identifiers; changed payload rejected')

    status, duplicate = upload(names[0], str(uuid.uuid4()))
    assert status == 409 and duplicate.get('code') == 'DUPLICATE_EREF_NUMBER', (status, duplicate)
    assert statistics()['totalFolders'] == initial + 20  # User chooses Skip.
    status, kept = upload(names[0], str(uuid.uuid4()), 'KEEP_BOTH')
    assert status == 202 and kept['posRecordId'] != results[0]['posRecordId'], (status, kept)
    matches = search(names[0])
    assert matches['totalElements'] == 2 and len({r['id'] for r in matches['items']}) == 2, matches
    assert statistics()['totalFolders'] == initial + 21
    print('PASS: skip leaves counts unchanged; keep-both creates two searchable records')

    # Concurrent retries of one request must agree on one durable result.
    name, key = PREFIX + '-CONCURRENT', str(uuid.uuid4())
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        simultaneous = list(pool.map(lambda _: upload(name, key), range(4)))
    assert all(s == 202 for s, _ in simultaneous), simultaneous
    assert len({r['posRecordId'] for _, r in simultaneous}) == 1, simultaneous
    assert len({r['jobId'] for _, r in simultaneous}) == 1, simultaneous
    assert statistics()['totalFolders'] == initial + 22
    print('PASS: concurrent idempotent requests create one record and job')

    status, _ = upload(PREFIX + '-INVALID', str(uuid.uuid4()), archive=b'not a zip')
    assert status in (400, 415, 422), status
    assert statistics()['totalFolders'] == initial + 22
    assert search(names[1])['totalElements'] == 1
    print('PASS: invalid archive leaves successful cases intact')
    if os.environ.get('WRO001_WAIT_PROCESSING') == '1':
        pending = {r['jobId']: (r['posRecordId'], name) for r, name in zip(results, names)}
        pending[kept['jobId']] = (kept['posRecordId'], names[0])
        pending[simultaneous[0][1]['jobId']] = (simultaneous[0][1]['posRecordId'], name)
        deadline = time.monotonic() + 600
        while pending and time.monotonic() < deadline:
            for job_id, (record_id, eref) in list(pending.items()):
                status, job = request('GET', '/ingestion-jobs/' + job_id)
                assert status == 200 and job['status'] != 'FAILED', (status, job)
                if job['status'] != 'COMPLETED':
                    continue
                status, record = request('GET', '/pos-records/' + record_id)
                assert status == 200, (status, record)
                assert record['erefNumber'] == eref, record
                assert record['policyholderName'] == 'Charlie Henry', record
                assert record['consultantName'] == 'John Davidson', record
                del pending[job_id]
            if pending:
                time.sleep(0.5)
        assert not pending, 'Timed out waiting for isolated OCR stub processing'
        assert any(r['consultantName'] == 'John Davidson' and r['folderCount'] >= 22
                   for r in statistics()['byConsultant'])
        print('PASS: all 22 saved cases completed processing with correct eRef, client, and rep')

        # Both copies must remain exportable without colliding paths.
        ids = [r['id'] for r in search(names[0])['items']]
        req = urllib.request.Request(BASE + '/pos-records/search-page-archive',
              data=json.dumps(ids).encode(), method='POST',
              headers={'Authorization': 'Bearer ' + TOKEN, 'Content-Type': 'application/json'})
        with urllib.request.urlopen(req, timeout=60) as response:
            exported = response.read()
        with zipfile.ZipFile(io.BytesIO(exported)) as archive:
            files = [n for n in archive.namelist() if not n.endswith('/')]
            assert len(files) >= 2 and len(set(n.split('/')[0].lower() for n in files)) == 2, files
            assert all(archive.read(n).startswith(b'%PDF-') for n in files), files
        print('PASS: both duplicate copies export into distinct folders with intact PDFs')
        status, detail = request('GET', '/pos-records/' + results[0]['posRecordId'])
        assert status == 200, (status, detail)
        rep = PREFIX + ' Updated Rep'
        status, updated = request('PATCH', '/pos-records/' + results[0]['posRecordId'],
            json.dumps({'expectedVersion': detail['version'], 'consultantName': rep}).encode(),
            {'Content-Type': 'application/merge-patch+json'})
        assert status == 200 and updated['consultantName'] == rep, (status, updated)
        assert any(r['consultantName'] == rep and r['folderCount'] == 1
                   for r in statistics()['byConsultant'])
        before_delete = statistics()['totalFolders']
        assert request('DELETE', '/pos-records/' + kept['posRecordId'])[0] == 204
        assert statistics()['totalFolders'] == before_delete - 1
        assert search(names[0])['totalElements'] == 1
        print('PASS: rep edits and soft deletion update statistics; the surviving copy remains searchable')
    print('ALL WRO-001 HTTP CHECKS PASSED')


if __name__ == '__main__':
    main()
