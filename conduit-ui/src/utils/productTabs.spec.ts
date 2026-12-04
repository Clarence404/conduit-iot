import { describe, expect, it } from 'vitest'
import { modelTabFromQuery, modelTabQuery, tabFromQuery, tabQuery } from './productTabs'

describe('tabFromQuery', () => {
  it('accepts the known tabs', () => {
    expect(tabFromQuery('basic')).toBe('basic')
    expect(tabFromQuery('model')).toBe('model')
    expect(tabFromQuery('devices')).toBe('devices')
    expect(tabFromQuery('firmware')).toBe('firmware')
  })

  it('defaults to basic for missing or unknown values', () => {
    expect(tabFromQuery(undefined)).toBe('basic')
    expect(tabFromQuery(null)).toBe('basic')
    expect(tabFromQuery('')).toBe('basic')
    expect(tabFromQuery('secrets')).toBe('basic')
  })

  it('uses the first value of a repeated query param', () => {
    expect(tabFromQuery(['model', 'devices'])).toBe('model')
    expect(tabFromQuery([null, 'model'])).toBe('basic')
  })
})

describe('tabQuery', () => {
  it('sets the tab and keeps other query params', () => {
    expect(tabQuery({ foo: 'bar' }, 'model')).toEqual({ foo: 'bar', tab: 'model' })
    expect(tabQuery({ tab: 'model' }, 'devices')).toEqual({ tab: 'devices' })
    expect(tabQuery({ tab: 'model', model: 'services' }, 'firmware')).toEqual({ tab: 'firmware' })
  })

  it('drops the param for the default tab', () => {
    expect(tabQuery({ tab: 'model', foo: 'bar' }, 'basic')).toEqual({ foo: 'bar' })
  })

  it('drops the inner model tab when leaving the model tab', () => {
    expect(tabQuery({ tab: 'model', model: 'services' }, 'devices')).toEqual({ tab: 'devices' })
    expect(tabQuery({ model: 'services' }, 'model')).toEqual({ tab: 'model', model: 'services' })
  })
})

describe('model sub-tab', () => {
  it('parses ?model= with properties as the default', () => {
    expect(modelTabFromQuery('services')).toBe('services')
    expect(modelTabFromQuery('properties')).toBe('properties')
    expect(modelTabFromQuery(undefined)).toBe('properties')
    expect(modelTabFromQuery('events')).toBe('properties')
    expect(modelTabFromQuery(['services', 'properties'])).toBe('services')
  })

  it('writes services and drops the default', () => {
    expect(modelTabQuery({ tab: 'model' }, 'services')).toEqual({ tab: 'model', model: 'services' })
    expect(modelTabQuery({ tab: 'model', model: 'services' }, 'properties')).toEqual({ tab: 'model' })
  })
})
