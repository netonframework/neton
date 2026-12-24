"""Validate and generate a client from the unmodified live Native test contract."""

import json
import os
from pathlib import Path
import subprocess


root = Path(os.environ["NETON_OPENAPI_EXTERNAL_DIR"]).resolve()
specification = root / "openapi.json"
assert json.loads(specification.read_text())["openapi"] == "3.2.1"
redocly = ["npm", "exec", "--yes", "--package=@redocly/cli@2.84.0", "--", "redocly"]


def run(*args):
    subprocess.run(args, cwd=root, check=True, timeout=90)


run(*redocly, "lint", str(specification), "--extends=spec")
run(*redocly, "generate-client", str(specification), "--output=client.ts",
    f"--server-url=http://127.0.0.1:{int((root / 'port').read_text())}")
run("npm", "exec", "--yes", "--package=typescript@5.9.3", "--", "tsc", "--strict",
    "--noEmitOnError", "--target", "es2022", "--module", "es2022", "--outDir", "compiled", "client.ts")
run("node", "--input-type=module", "-e", """
  import assert from 'node:assert/strict';
  import * as client from './compiled/client.js';
  const operations = Object.keys(client).filter(key => /post.*billing/i.test(key));
  assert.equal(operations.length, 1);
  const pages = Object.keys(client).filter(key => /get.*billing.*history.*page/i.test(key));
  assert.equal(pages.length, 1);
  const page = await client[pages[0]]({query: {ref_id: Number.MAX_SAFE_INTEGER}});
  assert.deepEqual(page.data, {
    byId: {hit: {receipt_id: '9007199254740991', count: 0}, miss: null},
    rows: [{receipt_id: '9007199254740991', count: 0}, null], groups: [[null], []], next_id: '9007199254740991'
  });
  await assert.rejects(() => client[pages[0]]({query: {ref_id: '9223372036854775808'}}),
    error => error instanceof client.ApiError && error.status === 400);
  const response = await client[operations[0]]({body: {count: 1}});
  assert.deepEqual(response.data, {receipt_id: 'new', count: 1});
  for (const body of [{}, {count: null}, {count: 0}, {count: 2147483648}]) {
    await assert.rejects(() => client[operations[0]]({body}),
      error => error instanceof client.ApiError && error.status === 400);
  }
  const maximum = await client[operations[0]]({body: {count: 2147483647}});
  assert.deepEqual(maximum.data, {receipt_id: 'new', count: 2147483647});
  // A lost response leaves the outcome unknown. A default client must not
  // silently retry the write or replace a caller's durable submission key.
  const realFetch = globalThis.fetch;
  const keys = [];
  try {
    globalThis.fetch = async (url, init) => {
      keys.push(new Headers(init.headers).get('Idempotency-Key'));
      throw new TypeError('response lost');
    };
    await assert.rejects(() => client[operations[0]]({body: {count: 1}},
      {headers: {'Idempotency-Key': 'billing-original'}}));
    assert.deepEqual(keys, ['billing-original']);
  } finally {
    globalThis.fetch = realFetch;
  }
  console.log('NETON_OPENAPI_EXTERNAL_CLIENT_OK');
""")
