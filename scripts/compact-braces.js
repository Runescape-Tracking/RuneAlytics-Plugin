// Puts opening braces on the line above, "} else {" on one line, and collapses runs of blank lines.
// Layout only: comments, strings and code are untouched. Saves about 5,000 tokens in the size check.
//
// Usage:  node scripts/compact-braces.js [--check]      (rewrites src/, or just lists files)
// Run it on an older branch before merging, so the merge doesn't conflict on brace lines.
const fs = require('fs')
const path = require('path')

const walk = d => fs.readdirSync(d, { withFileTypes: true })
    .flatMap(e => e.isDirectory() ? walk(path.join(d, e.name)) : [path.join(d, e.name)])
    .filter(f => f.endsWith('.java'))
// Same length as the source, with comments and strings blanked, so braces inside them are ignored.
const mask = s => s.replace(/"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\/\*[\s\S]*?\*\/|\/\/[^\n]*/g,
    m => m[0] === '/' ? m.replace(/[^\n]/g, '\u0001') : '_'.repeat(m.length))

function compact(src) {
    const lines = src.split('\n')
    const masked = mask(src).split('\n')
    const out = []
    const outMasked = []
    const join = (text, i) => {
        out[out.length - 1] = out[out.length - 1].trimEnd() + ' ' + text
        outMasked[outMasked.length - 1] = outMasked[outMasked.length - 1].trimEnd() + ' ' + masked[i].trim()
    }
    lines.forEach((line, i) => {
        const prev = out.length ? outMasked[outMasked.length - 1].trimEnd() : ''
        const code = masked[i].trim()
        // A brace after ; { } starts its own block, and a line ending in a comment can't take one.
        if (code === '{' && prev.trim() && !/[;{}\u0001]$/.test(prev)) return join(line.trim(), i)
        if (/^(else|catch|finally)\b/.test(code) && prev.trim() === '}') return join(line.trim(), i)
        if (!line.trim() && !prev && out.length && !out[out.length - 1].trim()) return
        out.push(line)
        outMasked.push(masked[i])
    })
    return out.join('\n')
}

let changed = 0
for (const f of walk('src')) {
    const before = fs.readFileSync(f, 'utf8')
    const after = compact(before)
    if (after === before) continue
    changed++
    if (process.argv.includes('--check')) console.log(f)
    else fs.writeFileSync(f, after)
}
console.log(`${changed} file(s) ${process.argv.includes('--check') ? 'to change' : 'changed'}`)
