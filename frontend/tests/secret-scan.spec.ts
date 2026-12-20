import { describe, expect, it } from 'vitest'
import { findSecretsInText, scanNodeSecrets, shannonEntropy } from '@/dsl/secret-scan'

// 测试用假密钥：满足「前缀 + 高熵」形态，但都是随手构造的占位串
const FAKE_SK = 'sk-live-AbCdEfGhIjKlMnOpQrStUvWx123456'
const FAKE_AWS = 'AKIAZ7Q2W8X4M9N3P6R5'
const FAKE_GITHUB = 'ghp_0123456789abcdefghijklmnopqrstuvwxyz'

describe('提示词疑似密钥检测', () => {
  it('常见前缀 + 高熵字符串会被识别，并脱敏预览', () => {
    const findings = findSecretsInText(`请使用这个 key：${FAKE_SK}`, 'systemPrompt')
    expect(findings).toHaveLength(1)
    expect(findings[0].kind).toContain('sk-')
    expect(findings[0].preview).not.toContain(FAKE_SK)
    expect(findings[0].preview).toContain('sk-l')
    expect(findings[0].preview).toContain('共')
  })

  it('识别 AWS / GitHub / Bearer 令牌', () => {
    expect(findSecretsInText(FAKE_AWS, 'a')[0]?.kind).toContain('AWS')
    expect(findSecretsInText(FAKE_GITHUB, 'a')[0]?.kind).toContain('GitHub')
    expect(findSecretsInText('Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345', 'a')[0]?.kind).toContain('Bearer')
  })

  it('占位符与普通提示词不误报', () => {
    expect(findSecretsInText('sk-CHANGE_ME_xxxxxxxxxxxxxxxx', 'a')).toEqual([])
    expect(findSecretsInText('请用中文回答用户的问题，并给出处。', 'a')).toEqual([])
    expect(findSecretsInText('sk-short', 'a')).toEqual([])
  })

  it('递归扫描节点配置里的提示词 / 模板字段', () => {
    const findings = scanNodeSecrets({
      model: 'deepseek-chat',
      systemPrompt: `key ${FAKE_SK}`,
      promptTemplate: '正常模板 {{ vars.question }}',
      mappings: [{ target: 'vars.x', template: `token ${FAKE_GITHUB}` }],
      body: { nodes: [{ config: { promptTemplate: `ignored ${FAKE_SK}` } }] },
    })
    expect(findings.map((f) => f.field)).toEqual([
      'systemPrompt',
      'mappings[0].template',
    ])
  })

  it('香农熵：随机串高于英文句子', () => {
    expect(shannonEntropy('a')).toBe(0)
    expect(shannonEntropy(FAKE_SK)).toBeGreaterThan(shannonEntropy('please answer the question in Chinese'))
  })
})