/** 提示词里的疑似密钥检测。
 *
 * 系统提示词、提示词模板会随 DSL、版本快照与执行事件保存，并不是保密位置。
 * 这里只做「常见密钥前缀 + 高熵」的启发式提醒，不阻断保存，也不把原文回显到界面。 */

export interface SecretFinding {
  /** 配置里的字段路径（如 systemPrompt、promptTemplate、mappings[0].template）。 */
  field: string
  /** 命中的密钥类型说明。 */
  kind: string
  /** 脱敏后的片段，仅用于让用户认出是哪一段。 */
  preview: string
}

interface PatternRule {
  kind: string
  re: RegExp
  /** 命中后取哪个捕获组作为待检密钥本体（默认整个匹配）。 */
  group?: number
}

const PATTERNS: PatternRule[] = [
  { kind: 'OpenAI / DeepSeek 等 sk- 密钥', re: /\bsk-[A-Za-z0-9_-]{16,}\b/g },
  { kind: 'Stripe 密钥', re: /\b(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}\b/g },
  { kind: 'AWS Access Key', re: /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/g },
  { kind: 'GitHub 令牌', re: /\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b|\bgithub_pat_[A-Za-z0-9_]{20,}\b/g },
  { kind: 'Slack 令牌', re: /\bxox[baprs]-[A-Za-z0-9-]{16,}\b/g },
  { kind: 'Google API Key', re: /\bAIza[0-9A-Za-z_-]{20,}\b/g },
  { kind: 'GitLab 令牌', re: /\bglpat-[A-Za-z0-9_-]{16,}\b/g },
  { kind: 'HuggingFace 令牌', re: /\bhf_[A-Za-z0-9]{20,}\b/g },
  { kind: 'JWT / Bearer 令牌', re: /\bBearer\s+([A-Za-z0-9._-]{20,})/g, group: 1 },
  { kind: 'JWT 令牌', re: /\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b/g },
]

const PLACEHOLDER = /(changeme|change_me|your[_-]|example|placeholder|xxxx|fake|dummy|sample|todo)/i
const SECRET_FIELD = /(prompt|template)/i

/** 香农熵（bit/char）。真实随机令牌大多在 3.5 以上，普通英文句子约 3.2 以下。 */
export function shannonEntropy(text: string): number {
  if (!text.length) return 0
  const counts = new Map<string, number>()
  for (const ch of text) counts.set(ch, (counts.get(ch) ?? 0) + 1)
  let entropy = 0
  for (const count of counts.values()) {
    const p = count / text.length
    entropy -= p * Math.log2(p)
  }
  return entropy
}

function looksLikeSecret(token: string): boolean {
  if (token.length < 16) return false
  if (PLACEHOLDER.test(token)) return false
  if (new Set(token).size < 6) return false
  return shannonEntropy(token) >= 3.2
}

function mask(token: string): string {
  if (token.length <= 8) return `${token.slice(0, 2)}…`
  return `${token.slice(0, 4)}…${token.slice(-2)}（共 ${token.length} 位）`
}

/** 扫描一段文本中的疑似密钥。同一位置只报告一次。 */
export function findSecretsInText(text: string, field: string): SecretFinding[] {
  if (!text) return []
  const findings: SecretFinding[] = []
  const seen = new Set<string>()
  for (const rule of PATTERNS) {
    rule.re.lastIndex = 0
    for (const match of text.matchAll(rule.re)) {
      const token = match[rule.group ?? 0]
      if (!token || !looksLikeSecret(token)) continue
      const key = `${field}:${token}`
      if (seen.has(key)) continue
      seen.add(key)
      findings.push({ field, kind: rule.kind, preview: mask(token) })
    }
  }
  return findings
}

/** 递归扫描节点配置里提示词 / 模板类字段。 */
export function scanNodeSecrets(config: Record<string, unknown>): SecretFinding[] {
  const findings: SecretFinding[] = []
  const walk = (value: unknown, path: string, keyName: string): void => {
    if (typeof value === 'string') {
      if (SECRET_FIELD.test(keyName)) {
        findings.push(...findSecretsInText(value, path))
      }
      return
    }
    if (Array.isArray(value)) {
      value.forEach((item, index) => walk(item, `${path}[${index}]`, keyName))
      return
    }
    if (value && typeof value === 'object') {
      for (const [key, child] of Object.entries(value as Record<string, unknown>)) {
        // 子图（loop.body / parallel.branches）是独立节点，由各自节点扫描，不在这里下钻
        if (key === 'body' || key === 'branches') continue
        const childPath = path ? `${path}.${key}` : key
        walk(child, childPath, key)
      }
    }
  }
  walk(config, '', '')
  return findings
}