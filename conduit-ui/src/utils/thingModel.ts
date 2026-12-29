/**
 * 物模型相关的前端逻辑：数据类型选项、属性与服务表单和请求体的互相转换及校验、显示格式化。
 * 表单里数值都用字符串保存，转换时才解析并校验。属性与服务参数共用同一套类型约束（单位、范围、小数位、枚举项）。
 * 选项、标签与错误文字都在调用时经词条取得（product.*），切换语言立即生效。
 */

import type {
  CodecView,
  DataType,
  EnumItem,
  PropertyRequest,
  PropertyView,
  ServiceParam,
  ServiceRequest,
  ServiceView,
} from '@/api/types'
import { t } from '@/i18n'

const DATA_TYPE_VALUES: DataType[] = ['DOUBLE', 'INT', 'BOOL', 'TEXT', 'ENUM']

/** 数据类型下拉选项（值与服务端 DataType 一致，名称按当前语言）。 */
export function dataTypeOptions(): { value: DataType; label: string }[] {
  return DATA_TYPE_VALUES.map((value) => ({ value, label: dataTypeLabel(value) }))
}

/** V0.2-A spec 2.3：INT/ENUM 存为 integer，与已有的浮点历史数据冲突 */
export function intEnumHint(): string {
  return t('product.property.intEnumHint')
}

/** 数据类型的名称；未知类型原样返回。 */
export function dataTypeLabel(type: DataType): string {
  return DATA_TYPE_VALUES.includes(type) ? t(`product.enums.dataType.${type}`) : type
}

/** 属性表单中随数据类型显示或隐藏的字段。 */
export interface FieldVisibility {
  range: boolean
  decimals: boolean
  enumItems: boolean
  intHint: boolean
}

/**
 * 按数据类型决定表单字段显隐：数值型（DOUBLE/INT）显示范围与小数位，ENUM 显示枚举项，
 * INT/ENUM 额外显示「已有数据的测点请选择浮点数」提示。toPropertyRequest 也依赖它，隐藏字段一律提交为 null。
 */
export function fieldVisibility(type: DataType): FieldVisibility {
  const numeric = type === 'DOUBLE' || type === 'INT'
  return {
    range: numeric,
    decimals: numeric,
    enumItems: type === 'ENUM',
    intHint: type === 'INT' || type === 'ENUM',
  }
}

/** 类型约束表单（属性与服务参数共用，由 ConstraintFields 组件编辑）：数值字段用字符串，便于区分「未填写」与 0 */
export interface ConstraintForm {
  dataType: DataType
  unit: string
  minValue: string
  maxValue: string
  decimals: string
  enumItems: { value: string; label: string }[]
}

/** 属性弹窗表单 */
export interface PropertyForm extends ConstraintForm {
  identifier: string
  name: string
  description: string
  /** 可写：开启后可在设备「影子」标签设置期望值 */
  writable: boolean
  /** 计算得出（由平台按公式算）；false 为设备上报。建好后不能改 */
  computed: boolean
  /** 公式，仅 computed 使用 */
  expression: string
}

/** 新增属性时的空表单，默认类型为浮点数。 */
export function emptyForm(): PropertyForm {
  return {
    identifier: '',
    name: '',
    dataType: 'DOUBLE',
    unit: '',
    minValue: '',
    maxValue: '',
    decimals: '',
    enumItems: [],
    description: '',
    writable: false,
    computed: false,
    expression: '',
  }
}

const text = (n: number | null) => (n === null ? '' : String(n))

/** 把已有属性转成编辑表单：null 变空串，枚举值转字符串。 */
export function formFromProperty(p: PropertyView): PropertyForm {
  return {
    identifier: p.identifier,
    name: p.name,
    ...constraintForm(p.dataType, p.unit, p.minValue, p.maxValue, p.decimals, p.enumItems),
    description: p.description ?? '',
    writable: p.writable,
    computed: !!p.expression,
    expression: p.expression ?? '',
  }
}

/** 去首尾空白，空串视为未填写返回 null。 */
function blankToNull(s: string): string | null {
  const v = s.trim()
  return v ? v : null
}

/** 解析可选数字：空白返回 null，非数字抛 Error（message 以 label 开头，可直接提示用户）。 */
function optionalNumber(s: string, label: string): number | null {
  const v = s.trim()
  if (!v) {
    return null
  }
  const n = Number(v)
  if (!Number.isFinite(n)) {
    throw new Error(t('product.validation.mustBeNumber', { label }))
  }
  return n
}

/** 解析可选整数：在 optionalNumber 基础上要求为整数，否则抛 Error。 */
function optionalInteger(s: string, label: string): number | null {
  const n = optionalNumber(s, label)
  if (n !== null && !Number.isInteger(n)) {
    throw new Error(t('product.validation.mustBeInteger', { label }))
  }
  return n
}

/** 解析后的类型约束 */
interface Constraints {
  unit: string | null
  min: number | null
  max: number | null
  decimals: number | null
  enumItems: EnumItem[] | null
}

/** 解析类型约束：按数据类型隐藏的字段一律为 null；格式错误抛出 Error（message 可直接提示用户） */
function parseConstraints(f: ConstraintForm): Constraints {
  const v = fieldVisibility(f.dataType)
  return {
    unit: blankToNull(f.unit),
    min: v.range ? optionalNumber(f.minValue, t('product.constraint.min')) : null,
    max: v.range ? optionalNumber(f.maxValue, t('product.constraint.max')) : null,
    decimals: v.decimals ? optionalInteger(f.decimals, t('product.constraint.decimals')) : null,
    enumItems: v.enumItems
      ? f.enumItems.map((item, i) => {
          const value = optionalInteger(item.value, t('product.validation.enumValueLabel', { n: i + 1 }))
          if (value === null) {
            throw new Error(t('product.validation.enumValueEmpty', { n: i + 1 }))
          }
          return { value, label: item.label.trim() }
        })
      : null,
  }
}

/** 已有约束转表单字段：null 变空串，枚举值转字符串 */
function constraintForm(
  dataType: DataType,
  unit: string | null,
  min: number | null,
  max: number | null,
  decimals: number | null,
  enumItems: EnumItem[] | null,
): ConstraintForm {
  return {
    dataType,
    unit: unit ?? '',
    minValue: text(min),
    maxValue: text(max),
    decimals: text(decimals),
    enumItems: (enumItems ?? []).map((i) => ({ value: String(i.value), label: i.label })),
  }
}

/** 表单转请求：隐藏的字段一律为 null；格式错误抛出 Error（message 可直接提示用户） */
export function toPropertyRequest(f: PropertyForm): PropertyRequest {
  if (f.computed && !f.expression.trim()) {
    throw new Error(t('product.formula.required'))
  }
  const c = parseConstraints(f)
  return {
    identifier: f.identifier.trim(),
    name: f.name.trim(),
    dataType: f.dataType,
    unit: c.unit,
    minValue: c.min,
    maxValue: c.max,
    decimals: c.decimals,
    enumItems: c.enumItems,
    description: blankToNull(f.description),
    // 计算字段固定为浮点数、不可下发；设备上报的不带公式
    writable: f.computed ? false : f.writable,
    ...(f.computed ? { expression: f.expression.trim() } : {}),
  }
}

/** 服务最多的输入参数个数（与服务端一致） */
export const MAX_SERVICE_PARAMS = 16
/** 服务超时秒数的范围与默认值（与服务端一致） */
export const SERVICE_TIMEOUT = { min: 5, max: 60, default: 10 } as const

/** 服务参数表单 */
export interface ServiceParamForm extends ConstraintForm {
  identifier: string
  name: string
  required: boolean
}

/** 服务弹窗表单；timeoutSeconds 由数字框编辑，直接是数字 */
export interface ServiceForm {
  identifier: string
  name: string
  description: string
  timeoutSeconds: number
  inputParams: ServiceParamForm[]
}

/** 新增参数时的空表单：浮点数、必填 */
export function emptyParamForm(): ServiceParamForm {
  return {
    identifier: '',
    name: '',
    required: true,
    ...constraintForm('DOUBLE', null, null, null, null, null),
  }
}

/** 新增服务时的空表单：无参数，超时 10 秒 */
export function emptyServiceForm(): ServiceForm {
  return { identifier: '', name: '', description: '', timeoutSeconds: SERVICE_TIMEOUT.default, inputParams: [] }
}

/** 已有服务转编辑表单 */
export function formFromService(s: ServiceView): ServiceForm {
  return {
    identifier: s.identifier,
    name: s.name,
    description: s.description ?? '',
    timeoutSeconds: s.timeoutSeconds,
    inputParams: s.inputParams.map((p) => ({
      identifier: p.identifier,
      name: p.name,
      required: p.required,
      ...constraintForm(p.dataType, p.unit, p.min, p.max, p.decimals, p.enumItems),
    })),
  }
}

/**
 * 服务表单转请求体（字段与服务端 ServiceRequest 一致）：标识、名称去空白，描述空串为 null，
 * 参数按类型解析约束；格式错误抛出 Error，message 以「参数 N」开头（按当前语言），可直接提示用户。其余规则（标识格式、唯一性等）由服务端校验。
 */
export function toServiceRequest(f: ServiceForm): ServiceRequest {
  const inputParams: ServiceParam[] = f.inputParams.map((p, i) => {
    let c: Constraints
    try {
      c = parseConstraints(p)
    } catch (e) {
      const name = p.identifier.trim() || t('product.validation.unnamed')
      throw new Error(t('product.validation.param', { n: i + 1, name, message: (e as Error).message }))
    }
    return {
      identifier: p.identifier.trim(),
      name: p.name.trim(),
      dataType: p.dataType,
      required: p.required,
      unit: c.unit,
      min: c.min,
      max: c.max,
      // 小数位只对 DOUBLE 参数有意义：INT 参数即使表单里残留了值也不提交
      decimals: p.dataType === 'DOUBLE' ? c.decimals : null,
      enumItems: c.enumItems,
    }
  })
  return {
    identifier: f.identifier.trim(),
    name: f.name.trim(),
    description: blankToNull(f.description),
    inputParams,
    timeoutSeconds: f.timeoutSeconds,
  }
}

/** 取值范围的显示文案：两端都有为「min ~ max」，只有一端为「≥ min」或「≤ max」，都没有为「—」。 */
export function formatRange(min: number | null, max: number | null): string {
  if (min !== null && max !== null) {
    return `${min} ~ ${max}`
  }
  if (min !== null) {
    return `≥ ${min}`
  }
  if (max !== null) {
    return `≤ ${max}`
  }
  return '—'
}

/** 解码器的显示名称；列表里找不到（如尚未加载）时退回原始名称。 */
export function codecLabel(codecs: CodecView[], name: string): string {
  return codecDisplayName(name, codecs.find((c) => c.name === name)?.displayName)
}

/** 解码器名称 → 词条键；服务端给的显示名称是中文，内置两种按名称翻译 */
const CODEC_KEYS: Record<string, string> = { 'standard-json': 'codec.standardJson', 'flat-json': 'codec.flatJson' }

/** 单个解码器的显示名称：内置解码器按名称翻译，其他用服务端的显示名称，没有时用原始名称 */
export function codecDisplayName(name: string, displayName?: string): string {
  return CODEC_KEYS[name] ? t(CODEC_KEYS[name]) : (displayName ?? name)
}
