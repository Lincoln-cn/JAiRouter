import { describe, it, expect } from 'vitest'
import { decodeJwtPayload } from '../jwt'

// JWT 的 payload 是 base64url + UTF-8；以下样本由 node 生成后去掉 padding
const HEADER = 'eyJhbGciOiJIUzI1NiJ9'
const UTF8_PAYLOAD =
  'eyJzdWIiOiLlvKDkuIkiLCJyb2xlcyI6WyJBRE1JTiJdLCJwZXJtaXNzaW9ucyI6WyJhOmIiXX0'
const URLSAFE_PAYLOAD = 'eyJzdWIiOiJhK2IvYz8iLCJuIjoxLCJwYWQiOiI_Pz8ifQ'

describe('decodeJwtPayload（#1819）', () => {
  it('中文账号名按 UTF-8 还原', () => {
    const payload = decodeJwtPayload(`${HEADER}.${UTF8_PAYLOAD}.sig`)
    expect(payload?.sub).toBe('张三')
    expect(payload?.roles).toEqual(['ADMIN'])
    expect(payload?.permissions).toEqual(['a:b'])
  })

  it('base64url 的 -/_ 还原为 +/', () => {
    const payload = decodeJwtPayload(`${HEADER}.${URLSAFE_PAYLOAD}.sig`)
    expect(payload?.sub).toBe('a+b/c?')
    expect(payload?.n).toBe(1)
    expect(payload?.pad).toBe('???')
  })

  it('带 padding 的 payload 同样可解', () => {
    expect(decodeJwtPayload(`${HEADER}.${UTF8_PAYLOAD}=.sig`)?.sub).toBe('张三')
  })

  it('段数不足 / 空 / 非 JSON 对象返回 null', () => {
    expect(decodeJwtPayload('')).toBeNull()
    expect(decodeJwtPayload('only-one-part')).toBeNull()
    expect(decodeJwtPayload(`${HEADER}..sig`)).toBeNull()
    expect(decodeJwtPayload(`${HEADER}.ImhlbGxvIg.sig`)).toBeNull()
  })
})
