/**
 * 共享的 model value-object JSON 编解码。
 *
 * <p>{@code ModelDescriptorJsonCodec} 是 {@code ModelDescriptor} 与 {@code ModelVariant} 的唯一权威 codec。
 *
 * <p>codec 边界拒绝：未知字段、缺失字段、错误类型、trailing token、duplicate field；对象字段按声明顺序写出；{@code Set<Enum>}
 * 字段（{@code inputModalities}）按枚举名排序输出，确保跨 JVM deterministic；{@code ModelVariant.protocolOptions}
 * 以嵌套 JSON object 写出，数值保持 JSON 数值类型。{@code ModelDescriptor.providerRef} / {@code modelRef}
 * 是采用规范正十进制字符串编码的目录资产引用，{@code modelId} 是上游 wire 模型标识。
 */
package fun.fengwk.kkstudio.harness.model.codec;
