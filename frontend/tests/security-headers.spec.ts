import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'

const FRONTEND = join(__dirname, '..')

describe('前端安全响应头与自托管字体', () => {
  const nginx = readFileSync(join(FRONTEND, 'nginx.conf'), 'utf-8')
  const html = readFileSync(join(FRONTEND, 'index.html'), 'utf-8')
  const fonts = readFileSync(join(FRONTEND, 'src', 'design', 'fonts.css'), 'utf-8')

  it('nginx 配置包含 CSP / nosniff / Referrer-Policy / frame 限制等响应头', () => {
    expect(nginx).toContain('Content-Security-Policy')
    expect(nginx).toContain("default-src 'self'")
    expect(nginx).toContain("script-src 'self'")
    expect(nginx).toContain("object-src 'none'")
    expect(nginx).toContain("frame-ancestors 'none'")
    expect(nginx).toContain('X-Content-Type-Options "nosniff"')
    expect(nginx).toContain('Referrer-Policy')
    expect(nginx).toContain('X-Frame-Options')
    expect(nginx).toContain('Permissions-Policy')
  })

  it('CSP 字体只允许同源，且 index.html 不再依赖外部字体服务', () => {
    expect(nginx).toContain("font-src 'self'")
    expect(html).not.toContain('fonts.googleapis.com')
    expect(html).not.toContain('fonts.gstatic.com')
    expect(html).not.toMatch(/<link[^>]+stylesheet/)
  })

  it('字体 CSS 只引用本地 /fonts/ 资源', () => {
    expect(fonts).toContain('@font-face')
    expect(fonts).toContain("url('/fonts/")
    expect(fonts).not.toMatch(/https?:\/\//)
  })
})