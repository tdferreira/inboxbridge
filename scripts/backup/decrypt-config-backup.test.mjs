import assert from 'node:assert/strict'
import { constants, createCipheriv, createHash, encapsulate, generateKeyPairSync, publicEncrypt, randomBytes } from 'node:crypto'
import { closeSync, fstatSync, mkdtempSync, openSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import test from 'node:test'
import { decryptBackup } from './decrypt-config-backup.mjs'

function fixture(legacy = false) {
  const keys = generateKeyPairSync(legacy ? 'rsa' : 'ml-kem-768', legacy ? { modulusLength: 3072 } : {})
  const fingerprint = createHash('sha256').update(keys.publicKey.export({ type: 'spki', format: 'der' })).digest('base64url')
  const kem = legacy ? null : encapsulate(keys.publicKey)
  const key = legacy ? randomBytes(32) : kem.sharedKey
  const nonce = randomBytes(12)
  const cipher = createCipheriv('aes-256-gcm', key, nonce)
  const backup = {
    format: `inboxbridge-encrypted-config-backup-v${legacy ? 1 : 2}`,
    algorithm: legacy ? 'RSA-OAEP-SHA256 + AES-256-GCM' : 'ML-KEM-768 + AES-256-GCM',
    publicKeyFingerprint: fingerprint,
    encryptedKey: legacy ? publicEncrypt({ key: keys.publicKey, padding: constants.RSA_PKCS1_OAEP_PADDING, oaepHash: 'sha256' }, key).toString('base64') : null,
    encapsulation: kem?.ciphertext.toString('base64'), nonce: nonce.toString('base64'),
  }
  if (!legacy) cipher.setAAD(Buffer.from(`${backup.format}\n${backup.algorithm}\n${fingerprint}`))
  const plaintext = Buffer.from('{"synthetic":true}')
  backup.ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final(), cipher.getAuthTag()]).toString('base64')
  return { backup, plaintext, pem: keys.privateKey.export({ type: 'pkcs8', format: 'pem' }) }
}

test('recovers ML-KEM exports with standard Node crypto', () => {
  const f = fixture()
  assert.deepEqual(decryptBackup(f.backup, f.pem), f.plaintext)
})

test('recovers explicit legacy RSA and historical envelopes without a format field', () => {
  const f = fixture(true)
  assert.deepEqual(decryptBackup(f.backup, f.pem), f.plaintext)
  delete f.backup.format
  assert.deepEqual(decryptBackup(f.backup, f.pem), f.plaintext)
})

test('rejects another recipient, modified data, metadata and malformed envelopes', () => {
  const f = fixture()
  assert.throws(() => decryptBackup(f.backup, fixture().pem), /recipient/)
  for (const field of ['encapsulation', 'ciphertext', 'nonce']) {
    const bytes = Buffer.from(f.backup[field], 'base64'); bytes[0] ^= 1
    assert.throws(() => decryptBackup({ ...f.backup, [field]: bytes.toString('base64') }, f.pem), field)
  }
  for (const change of [{ algorithm: 'RSA-OAEP-SHA256 + AES-256-GCM' }, { format: 'unknown' },
    { encryptedKey: 'unexpected' }, { encapsulation: '' }, { nonce: '' }, { ciphertext: '' }]) {
    assert.throws(() => decryptBackup({ ...f.backup, ...change }, f.pem))
  }
})

test('CLI authenticates before writing, creates private files and refuses overwrites', () => {
  const directory = mkdtempSync(join(tmpdir(), 'inboxbridge-backup-test-'))
  try {
    const f = fixture()
    const backup = join(directory, 'backup.json'); const key = join(directory, 'private.pem'); const output = join(directory, 'recovered.json')
    writeFileSync(backup, JSON.stringify(f.backup)); writeFileSync(key, f.pem, { mode: 0o600 })
    const script = fileURLToPath(new URL('./decrypt-config-backup.mjs', import.meta.url))
    const run = (input = 'backup.json', recipient = 'private.pem', target = 'recovered.json') =>
      spawnSync(process.execPath, [script, input, recipient, target], { cwd: directory, encoding: 'utf8' })
    for (const unsafe of ['../other', backup, 'sub/file', '..', 'sub\\file', 'C:input']) {
      for (const args of [[unsafe], [undefined, unsafe], [undefined, undefined, unsafe]]) {
        assert.match(run(...args).stderr, /plain filenames/)
      }
    }
    symlinkSync(backup, join(directory, 'link'))
    assert.equal(run('link').status, 1)
    assert.equal(run(undefined, undefined, 'link').status, 1)
    const invalid = { ...f.backup, ciphertext: randomBytes(32).toString('base64') }
    writeFileSync(backup, JSON.stringify(invalid))
    assert.equal(run().status, 1)
    assert.throws(() => readFileSync(output), { code: 'ENOENT' })
    writeFileSync(backup, JSON.stringify(f.backup))
    assert.equal(run().status, 0)
    const recovered = openSync(output, 'r')
    try {
      const retry = run()
      assert.equal(retry.status, 1)
      assert.match(retry.stderr, /EEXIST/)
      const stat = fstatSync(recovered)
      assert.equal(stat.mode & 0o777, 0o600)
      assert.equal(stat.nlink, 1)
      assert.deepEqual(readFileSync(recovered), f.plaintext)
    } finally { closeSync(recovered) }
  } finally { rmSync(directory, { recursive: true, force: true }) }
})
