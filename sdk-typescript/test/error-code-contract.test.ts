import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { decodeError } from '../src/protocol/payloads.js';
import { ErrorCode } from '../src/protocol/types.js';

// The Java server owns the v1 wire assignments. Read the source instead of
// reproducing a second hard-coded table that can drift with the SDK.
const java = readFileSync(new URL(
  '../../protocol/src/main/java/com/vibe/protocol/ErrorCode.java', import.meta.url), 'utf8');
const entries = [...java.matchAll(/^\s+([A-Z][A-Z_]+)\(0x([\dA-Fa-f]+),/gm)]
  .map(([, name, hex]) => [name, Number.parseInt(hex, 16)] as const);
assert.ok(entries.length >= 20, 'Java error code reference was not parsed');
assert.equal(new Set(entries.map(([, code]) => code)).size, entries.length);

test('TypeScript error names and wire values exactly match the Java protocol', () => {
  const sdkEntries = Object.entries(ErrorCode).filter(([, value]) => typeof value === 'number');
  assert.deepEqual(Object.fromEntries(sdkEntries), Object.fromEntries(entries));
});

test('every Java error payload decodes to the same TypeScript meaning', () => {
  const mismatches: string[] = [];
  for (const [name, code] of entries) {
    // Independent eight-byte wire payload: code, empty string, empty blob.
    const bytes = Uint8Array.of(code >>> 8, code & 0xff, 0, 0, 0, 0, 0, 0);
    const decoded = decodeError(bytes);
    if (decoded.errorCode !== code || ErrorCode[decoded.errorCode] !== name) {
      mismatches.push(`${name} 0x${code.toString(16)} -> ${ErrorCode[decoded.errorCode]}`);
    }
  }
  assert.deepEqual(mismatches, []);
});
