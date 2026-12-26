import test from 'node:test'
import assert from 'node:assert/strict'
import { budgetCanonical, budgetSign, parseBudget } from '../src/budget.ts'

const KEY_HEX = '000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f'
const GOLDEN = 'v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;exp=4102444800;kid=k1;sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b'

function key() {
  return Buffer.from(KEY_HEX, 'hex')
}

test('budget sign matches golden vector', () => {
  const payload = budgetCanonical('tok-budget-3', 3, 1048576, 500000, 3, 4102444800, 'k1')
  assert.equal(`${payload};sig=${budgetSign(payload, key())}`, GOLDEN)
})

test('parseBudget valid', () => {
  const b = parseBudget(GOLDEN, { k1: key() }, 1798000000)
  assert.equal(b.id, 'tok-budget-3')
  assert.equal(b.kid, 'k1')
  assert.equal(b.calls, 3)
  assert.equal(b.depth, 3)
  assert.equal(b.exp, 4102444800)
})

test('parseBudget negatives: bad_signature / expired / unknown_kid / malformed', () => {
  const keys = { k1: key() }
  assert.throws(() => parseBudget(GOLDEN.replace('calls=3', 'calls=4'), keys, 1798000000),
    (e: any) => e.code === 'DUBBOX_BUDGET_INVALID' && e.details.cause === 'bad_signature')
  assert.throws(() => parseBudget(GOLDEN, keys, 4102444800 + 31),
    (e: any) => e.details.cause === 'expired')
  assert.ok(parseBudget(GOLDEN, keys, 4102444800 + 30), 'within skew should be valid')
  assert.throws(() => parseBudget(GOLDEN, {}, 1798000000),
    (e: any) => e.details.cause === 'unknown_kid' && e.grpcCode === 3 && e.httpStatus === 400)
  for (const bad of [
    'v1;calls=3;id=tok;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=00',
    'v1;id=tok;calls=x;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=' + '0'.repeat(64),
    'v1;id=tok;calls=1;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=89EF6D6191D6FFF4676E60B11181547F21C4BE555DCB89F52D3537EE4FB4CB3B',
    '',
  ]) {
    assert.throws(() => parseBudget(bad, keys, 1798000000),
      (e: any) => e.details.cause === 'malformed', `token=${bad}`)
  }
})
