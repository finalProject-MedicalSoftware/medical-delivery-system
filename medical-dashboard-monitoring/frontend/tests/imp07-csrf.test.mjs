import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { validBffMutation } from '../app/lib/bff-csrf.ts';

function request(origin, header, cookie) {
  return {
    nextUrl: { origin: 'https://nevo.example' },
    headers: new Headers({ ...(origin ? { origin } : {}), ...(header ? { 'x-xsrf-token': header } : {}) }),
    cookies: { get: () => cookie ? { value: cookie } : undefined },
  };
}

test('BFF mutation accepts same-origin double-submit token', () => {
  assert.equal(validBffMutation(request('https://nevo.example', 'token-1', 'token-1')), true);
});

test('BFF mutation rejects foreign origin, absent origin, or mismatched token', () => {
  assert.equal(validBffMutation(request('https://attacker.example', 'token-1', 'token-1')), false);
  assert.equal(validBffMutation(request(null, 'token-1', 'token-1')), false);
  assert.equal(validBffMutation(request('https://nevo.example', 'wrong', 'token-1')), false);
  assert.equal(validBffMutation(request('https://nevo.example', null, 'token-1')), false);
});
