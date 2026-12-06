import { describe, it, expect } from 'vitest'
import { toApiBody } from '../playground'

describe('toApiBody 请求体字段映射（#1505）', () => {
  it('chat 的 camelCase 参数映射为后端 snake_case', () => {
    const body = toApiBody({
      model: 'qwen3:4b',
      messages: [{ role: 'user', content: 'hi' }],
      stream: true,
      maxTokens: 1024,
      temperature: 0.7,
      topP: 0.9,
      topK: 40,
      frequencyPenalty: 0.1,
      presencePenalty: 0.2,
      user: 'u1'
    })

    expect(body).toEqual({
      model: 'qwen3:4b',
      messages: [{ role: 'user', content: 'hi' }],
      stream: true,
      max_tokens: 1024,
      temperature: 0.7,
      top_p: 0.9,
      top_k: 40,
      frequency_penalty: 0.1,
      presence_penalty: 0.2,
      user: 'u1'
    })
    expect(body).not.toHaveProperty('maxTokens')
    expect(body).not.toHaveProperty('topP')
  })

  it('embedding / rerank / image 的参数同样映射', () => {
    expect(toApiBody({ encodingFormat: 'float', dimensions: 512 })).toEqual({
      encoding_format: 'float',
      dimensions: 512
    })
    expect(toApiBody({ query: 'q', documents: ['a'], topN: 3, returnDocuments: true })).toEqual({
      query: 'q',
      documents: ['a'],
      top_n: 3,
      return_documents: true
    })
    expect(
      toApiBody({ prompt: 'p', n: 1, size: '1024x1024', quality: 'hd', responseFormat: 'url' })
    ).toEqual({ prompt: 'p', n: 1, size: '1024x1024', quality: 'hd', response_format: 'url' })
  })

  it('未登记的键原样保留，undefined 不进入请求体', () => {
    const body = toApiBody({
      model: 'm',
      customField: 'keep-me',
      stop: ['x'],
      maxTokens: undefined,
      temperature: 0
    })

    expect(body).toEqual({ model: 'm', customField: 'keep-me', stop: ['x'], temperature: 0 })
    expect(body).not.toHaveProperty('maxTokens')
  })
})
