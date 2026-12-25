// Plugin Hub size check: the review bot skips automatic review above 200k tokens.
// Counts src/main/java with comments removed, using the cl100k tokenizer. The bot's method is not
// published; this reproduced its "205k" for commit b06a1518 (204,896).
//
// Setup (outside the repo is fine):  npm install --no-save gpt-tokenizer
// Usage:                             node scripts/count-tokens.js [git-ref] [--files]
const { execFileSync } = require('child_process')
const { encode } = require('gpt-tokenizer/cjs/encoding/cl100k_base')

const LIMIT = 200000
const args = process.argv.slice(2)
const ref = args.find(a => !a.startsWith('--')) || 'HEAD'
const git = (...a) => execFileSync('git', a, { maxBuffer: 1e8 }).toString()
// Strings and chars are matched first so "//" inside them is not taken for a comment.
const strip = s => s.replace(/"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, m => (m[0] === '/' ? '' : m))

const rows = git('ls-tree', '-r', '--name-only', ref, 'src/main/java').trim().split('\n')
    .filter(f => f.endsWith('.java'))
    .map(f => [encode(strip(git('show', `${ref}:${f}`))).length, f.split('/').pop()])
    .sort((a, b) => b[0] - a[0])
const total = rows.reduce((a, r) => a + r[0], 0)
if (args.includes('--files')) rows.forEach(r => console.log(String(r[0]).padStart(7), r[1]))
console.log(`${ref}: ${total} tokens, ${LIMIT - total} left of ${LIMIT}`)
if (total > LIMIT) process.exitCode = 1
