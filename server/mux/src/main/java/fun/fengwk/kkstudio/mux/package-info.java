/**
 * Byte-stream framing and multiplexing. The carrier owner authenticates plaintext connections
 * before starting Mux; Noise responders decide whether to accept the peer identity and opaque AUTH
 * bytes. Stream handlers separately acknowledge or reset incoming OPEN requests. A stream's output
 * can close independently of its input, while closing the stream aborts both directions. Data
 * writes can return once queued and are not delivery or business acknowledgments.
 */
package fun.fengwk.kkstudio.mux;
