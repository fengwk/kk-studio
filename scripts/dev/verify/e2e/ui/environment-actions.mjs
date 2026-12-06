/**
 * Environment 卡片底部动作 inventory，顺序与前端渲染一致；管理动作由管理模态单独验证。
 *
 * node:test 锁定五项卡片集合及中英文匹配语义，避免动作增减后断言漂移。
 */
export const ENVIRONMENT_CARD_ACTIONS = [
  ['Install', /安装|Install/],
  ['Manage', /管理|Manage/],
  ['Edit', /编辑|Edit/],
  ['Archive', /归档|Archive Environment/],
  ['Delete', /删除|Delete/],
]
