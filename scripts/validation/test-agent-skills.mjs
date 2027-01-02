import assert from 'node:assert/strict'
import { existsSync, globSync, lstatSync, readFileSync, readlinkSync, realpathSync } from 'node:fs'
import { basename, dirname, join, resolve } from 'node:path'
import test from 'node:test'

const root = resolve(import.meta.dirname, '../..')
const directory = join(root, '.agents/skills')
const names = globSync('*/SKILL.md', { cwd: directory }).map(path => dirname(path)).sort()
const read = path => readFileSync(join(root, path), 'utf8').replaceAll('\r\n', '\n')

test('AGENTS.md links to every shared skill exactly once under its own name', () => {
  assert.ok(names.length, 'Missing project skills')
  const index = read('AGENTS.md').split('### Shared skills\n')[1]?.split('\n## ')[0]
  assert.ok(index, 'Missing shared skills index in AGENTS.md')
  const links = [...index.matchAll(/\[`?([\w-]+)`?\]\(([^)]+\/SKILL\.md)\)/g)]
  assert.deepEqual(links.map(([, name, path]) => [name, path]).sort(),
    names.map(name => [name, `.agents/skills/${name}/SKILL.md`]))
})

test('tool directories cannot maintain separate copies of shared skills', () => {
  for (const path of globSync('.*/skills/*/SKILL.md', { cwd: root })) {
    const name = basename(dirname(path))
    if (!names.includes(name)) continue
    assert.equal(realpathSync(join(root, path)), join(realpathSync(directory), name, 'SKILL.md'),
      `Edit .agents/skills/${name}/SKILL.md instead of keeping a copy at ${path}`)
  }
})

test('skills have portable names, descriptions and working relative links', () => {
  for (const name of names) {
    assert.match(name, /^[a-z0-9]+(-[a-z0-9]+)*$/)
    assert.ok(name.length <= 64, name)
    const folder = `.agents/skills/${name}`
    const skill = read(`${folder}/SKILL.md`)
    const header = skill.match(/^---\n([\s\S]+?)\n---\n/)?.[1]
    assert.ok(header, `Missing front matter in ${name}`)
    assert.equal(header.match(/^name: (.+)$/m)?.[1], name)
    assert.match(header, /^description: \S.{0,1023}$/m, name)
    for (const [, path] of skill.matchAll(/\]\((\.\.?\/[^)#]+)(?:#[^)]*)?\)/g)) {
      assert.ok(existsSync(join(root, folder, path)), `Broken link in ${name}: ${path}`)
    }
  }
})

for (const tool of ['.claude', '.codex', '.kiro']) {
  test(`${tool}/skills points to the shared directory`, t => {
    const link = join(root, tool, 'skills')
    // Git with core.symlinks=false checks out the target as plain text.
    // The Linux CI checkout must always contain real links.
    if (!process.env.GITHUB_ACTIONS && lstatSync(link).isFile()) {
      assert.equal(read(`${tool}/skills`), '../.agents/skills')
      return t.skip('Symlinks unavailable. Use the AGENTS.md index.')
    }
    assert.equal(readlinkSync(link), '../.agents/skills')
    assert.equal(realpathSync(link), realpathSync(directory))
  })
}

test('tool instructions refer back to AGENTS.md', () => {
  for (const file of ['CLAUDE.md', 'GEMINI.md']) {
    assert.match(read(file).trim(), /^@(?:\.\/)?AGENTS\.md$/, file)
  }
  assert.match(read('.github/copilot-instructions.md'), /\]\(\.\.\/AGENTS\.md\)/)
})
