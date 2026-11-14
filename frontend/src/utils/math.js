import katex from 'katex'

/** Replace math with inert tokens before Markdown parsing; never parse math inside code. */
export function prepareMath(source) {
  const rendered = []
  const parts = source.split(/(```[\s\S]*?```|`[^`\n]*`)/g)
  const text = parts.map((part, index) => {
    if (index % 2 === 1) return part
    return part.replace(/(?<!\\)\$\$([\s\S]+?)\$\$|\\\[([\s\S]+?)\\\]|\\\((.+?)\\\)|(?<!\\)\$([^$\n]+?)\$/g,
      (match, blockDollar, blockBracket, inlineBracket, inlineDollar) => {
        const expression = blockDollar ?? blockBracket ?? inlineBracket ?? inlineDollar
        if (!expression?.trim() || expression.length > 2000) return match
        try {
          const html = katex.renderToString(expression, {
            displayMode: blockDollar != null || blockBracket != null,
            throwOnError: false, trust: false, maxExpand: 50, maxSize: 10, output: 'html'
          })
          const token = `MATHPLACEHOLDER${rendered.length}END`
          rendered.push(html)
          return token
        } catch { return match }
      })
  }).join('')
  return { text, restore: html => html.replace(/MATHPLACEHOLDER(\d+)END/g,
    (token, index) => rendered[Number(index)] ?? token) }
}
