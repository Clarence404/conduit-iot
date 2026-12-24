import { afterEach, describe, expect, it } from 'vitest'
import { AxiosError, type AxiosResponse } from 'axios'
import { setLocale } from '@/i18n'
import { assignmentErrors, problemBody, problemCode, problemErrors, problemMessage, problemPath, versionConflict } from './errors'

function axiosError(response?: Partial<AxiosResponse>) {
  const error = new AxiosError('boom')
  if (response) {
    error.response = response as AxiosResponse
  }
  return error
}

describe('problemMessage', () => {
  it('uses ProblemDetail detail when present', () => {
    expect(problemMessage(axiosError({ status: 409, data: { detail: '资源已存在' } }))).toBe('资源已存在')
  })

  it('falls back to status code', () => {
    expect(problemMessage(axiosError({ status: 500, data: {} }))).toBe('请求失败（500）')
  })

  it('reports network errors', () => {
    expect(problemMessage(axiosError())).toBe('无法连接服务器')
  })

  it('handles plain errors', () => {
    expect(problemMessage(new Error('x'))).toBe('x')
    expect(problemMessage('weird')).toBe('未知错误')
  })

  describe('in English', () => {
    afterEach(() => setLocale('zh-CN', { persist: false }))

    it('uses English fallbacks for network, status and unknown errors', () => {
      setLocale('en', { persist: false })
      expect(problemMessage(axiosError())).toBe('Unable to reach the server')
      expect(problemMessage(axiosError({ status: 502, data: {} }))).toBe('Request failed (502)')
      expect(problemMessage('weird')).toBe('Unknown error')
    })

    it('returns the server detail verbatim when the problem has a code', () => {
      setLocale('en', { persist: false })
      expect(problemMessage(axiosError({ status: 409, data: { code: 'DEVICE_OFFLINE', detail: 'The device is offline' } }))).toBe('The device is offline')
    })
  })
})

describe('problemErrors', () => {
  it('extracts the errors list of a ProblemDetail', () => {
    const error = axiosError({
      status: 400,
      data: { detail: '导入失败', errors: [{ identifier: 'Ua', message: '数据类型不可修改' }, { identifier: null, message: '超过上限' }] },
    })
    expect(problemErrors(error)).toEqual([
      { identifier: 'Ua', message: '数据类型不可修改' },
      { identifier: null, message: '超过上限' },
    ])
  })

  it('returns an empty list when there is no errors array', () => {
    expect(problemErrors(axiosError({ status: 400, data: { detail: 'x' } }))).toEqual([])
    expect(problemErrors(new Error('x'))).toEqual([])
  })
})

describe('problemCode', () => {
  it('reads the stable code of a ProblemDetail', () => {
    expect(problemCode(axiosError({ status: 409, data: { detail: '设备不在线', code: 'DEVICE_OFFLINE' } }))).toBe('DEVICE_OFFLINE')
  })

  it('is null without a code or for non-HTTP errors', () => {
    expect(problemCode(axiosError({ status: 400, data: { detail: 'x' } }))).toBeNull()
    expect(problemCode(axiosError())).toBeNull()
    expect(problemCode(new Error('x'))).toBeNull()
  })
})

describe('ProblemDetail extra properties', () => {
  it('reads assignment errors only for ASSIGNMENT_INVALID', () => {
    const err = axiosError({
      status: 400,
      data: { code: 'ASSIGNMENT_INVALID', errors: [{ deviceKey: 'inv-1', code: 'DEVICE_RETIRED' }, { deviceKey: 'x', code: 'DEVICE_NOT_FOUND' }] },
    })
    expect(assignmentErrors(err)).toEqual([
      { deviceKey: 'inv-1', code: 'DEVICE_RETIRED' },
      { deviceKey: 'x', code: 'DEVICE_NOT_FOUND' },
    ])
    expect(assignmentErrors(axiosError({ status: 400, data: { code: 'OTHER', errors: [{ deviceKey: 'a' }] } }))).toEqual([])
  })

  it('reads version conflicts and paths', () => {
    const conflict = axiosError({ status: 409, data: { code: 'DASHBOARD_VERSION_CONFLICT', version: 4, updatedByName: '张三' } })
    expect(versionConflict(conflict)).toEqual({ version: 4, updatedByName: '张三' })
    expect(versionConflict(axiosError({ status: 409, data: { code: 'DASHBOARD_NAME_EXISTS' } }))).toBeNull()
    expect(problemPath(axiosError({ status: 400, data: { code: 'INVALID_LAYOUT', path: 'widgets[3].config' } }))).toBe('widgets[3].config')
    expect(problemPath(axiosError())).toBeNull()
    expect(problemBody(new Error('x'))).toBeNull()
  })
})
