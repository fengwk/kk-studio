/**
 * 跨模块复用的文本边界：{@link fun.fengwk.kkstudio.common.text.NullCharacters} 是外部只读文本与 JSON 树中 U+0000 替换为
 * U+FFFD 的唯一公共函数。
 *
 * <p>本包只依赖 JDK 与 Jackson 节点树，不承载入口判断、写库适配或业务语义；调用方在各自唯一解码点决定何时调用。
 */
package fun.fengwk.kkstudio.common.text;
