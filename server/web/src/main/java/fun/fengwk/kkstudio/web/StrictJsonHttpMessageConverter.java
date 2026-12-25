package fun.fengwk.kkstudio.web;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonView;
import org.jspecify.annotations.Nullable;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.converter.json.MappingJacksonInputMessage;
import org.springframework.util.StreamUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.exc.InvalidDefinitionException;
import tools.jackson.databind.introspect.AnnotatedField;
import tools.jackson.databind.introspect.AnnotatedParameter;
import tools.jackson.databind.introspect.BeanPropertyDefinition;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.text.NullCharacters;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.AnnotatedArrayType;
import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 公开 JSON 请求体的单次有界流式解析、必填校验与类型转换器。
 *
 * <p>反序列化请求体时直接将有界 {@link InputStream}（上限 {@link #MAX_BODY_BYTES}）交给 Jackson 一次流式解析为 {@link
 * JsonNode}，在同一棵树上依据字段或 record 组件的 {@link Nullable}
 * 类型注解递归校验必填属性并报告完整属性路径，随后直接由同一棵树转换为目标类型，不二次缓冲字节数组也不二次解析 JSON。响应写出沿用父类行为。
 */
public class StrictJsonHttpMessageConverter extends JacksonJsonHttpMessageConverter {

  /**
   * 公开 JSON 请求体的传输上限（UTF-8 字节）。
   *
   * <p>配置导入允许最多 8 × 1024² 个 UTF-16 单元；常规 UTF-8 JSON 编码的 YAML 字段最多约 24 MiB，需为请求其余字段留余量。
   */
  public static final int MAX_BODY_BYTES = 32 * 1024 * 1024;

  private static final String JSON_VIEW_HINT = JsonView.class.getName();

  private final int maxBodyBytes;
  private final ConcurrentMap<Class<?>, List<Property>> metadata = new ConcurrentHashMap<>();

  public StrictJsonHttpMessageConverter(JsonMapper mapper) {
    this(mapper, MAX_BODY_BYTES);
  }

  StrictJsonHttpMessageConverter(JsonMapper mapper, int maxBodyBytes) {
    super(mapper);
    if (maxBodyBytes <= 0) {
      throw new IllegalArgumentException("maxBodyBytes must be positive");
    }
    this.maxBodyBytes = maxBodyBytes;
  }

  @Override
  public Object read(
      ResolvableType type, HttpInputMessage inputMessage, @Nullable Map<String, Object> hints)
      throws IOException, HttpMessageNotReadableException {
    MethodParameter parameter =
        type.getSource() instanceof MethodParameter methodParameter ? methodParameter : null;
    Class<?> contextClass =
        parameter != null
            ? parameter.getContainingClass()
            : (hints != null ? (Class<?>) hints.get("contextClass") : null);
    AnnotatedType annotatedType =
        parameter != null ? parameter.getParameter().getAnnotatedType() : null;
    JavaType javaType = getJavaType(type.getType(), contextClass);
    return readValidated(javaType, annotatedType, inputMessage, hints);
  }

  @Override
  protected Object readInternal(Class<?> clazz, HttpInputMessage inputMessage)
      throws IOException, HttpMessageNotReadableException {
    JavaType javaType = getJavaType(clazz, null);
    return readValidated(javaType, null, inputMessage, null);
  }

  private Object readValidated(
      JavaType javaType,
      @Nullable AnnotatedType annotatedType,
      HttpInputMessage inputMessage,
      @Nullable Map<String, Object> hints)
      throws IOException {
    if (inputMessage instanceof MappingJacksonInputMessage) {
      throw new UnsupportedOperationException(
          "MappingJacksonInputMessage is not supported, use hints instead");
    }
    if (inputMessage.getHeaders().getContentLength() > maxBodyBytes) {
      throw payloadTooLarge();
    }

    MediaType contentType = inputMessage.getHeaders().getContentType();
    Charset charset = getCharset(contentType);
    ObjectMapper mapper = getMapper();
    ObjectReader reader = mapper.readerFor(javaType);
    if (hints != null && hints.containsKey(JSON_VIEW_HINT)) {
      reader = reader.withView((Class<?>) hints.get(JSON_VIEW_HINT));
    }
    reader = customizeReader(reader, javaType);

    InputStream bounded =
        new BoundedInputStream(StreamUtils.nonClosing(inputMessage.getBody()), maxBodyBytes);
    JsonNode tree;
    try {
      if (isUnicodeCharset(charset)) {
        tree = reader.readTree(bounded);
      } else {
        tree = reader.readTree(new InputStreamReader(bounded, charset));
      }
    } catch (JacksonException error) {
      if (isBodyTooLarge(error)) {
        throw payloadTooLarge();
      }
      throw new HttpMessageNotReadableException(
          "JSON parse error: " + error.getOriginalMessage(), error, inputMessage);
    }

    if (tree == null || tree.isMissingNode()) {
      throw new HttpMessageNotReadableException(
          "No content to map due to end-of-input", inputMessage);
    }
    rejectNullCharacters(tree);

    // 构造器和自定义 setter 可能先拒绝 null；先在同一棵树上确保必填错误包含完整属性路径。
    validatePresence(tree, javaType, annotatedType, "");

    try {
      return reader.readValue(tree);
    } catch (InvalidDefinitionException error) {
      throw new HttpMessageConversionException("Type definition error: " + error.getType(), error);
    } catch (JacksonException error) {
      throw new HttpMessageNotReadableException(
          "JSON parse error: " + error.getOriginalMessage(), error, inputMessage);
    }
  }

  private static void rejectNullCharacters(JsonNode tree) {
    var path = NullCharacters.firstNullPath(tree);
    if (path.isPresent()) {
      String field = path.get().isEmpty() ? "request body" : path.get();
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, field + " must not contain NUL");
    }
  }

  private static boolean isUnicodeCharset(Charset charset) {
    String name = charset.name();
    return "UTF-8".equals(name)
        || "UTF-16".equals(name)
        || "UTF-16BE".equals(name)
        || "UTF-16LE".equals(name)
        || "UTF-32".equals(name)
        || "UTF-32BE".equals(name)
        || "UTF-32LE".equals(name);
  }

  private static boolean isBodyTooLarge(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof BodyTooLargeException) {
        return true;
      }
    }
    return false;
  }

  private static ResponseStatusException payloadTooLarge() {
    return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "request body is too large");
  }

  private void validatePresence(
      JsonNode node, JavaType type, @Nullable AnnotatedType annotated, String path) {
    if (node == null || node.isNull() || type == null) {
      return;
    }
    if (node.isArray() && type.getContentType() != null) {
      AnnotatedType element =
          annotated instanceof AnnotatedArrayType array
              ? array.getAnnotatedGenericComponentType()
              : typeArgument(annotated, 0);
      for (int i = 0; i < node.size(); i++) {
        String child = path + "[" + i + "]";
        requireElement(node.get(i), type.getContentType(), element, child);
        validatePresence(node.get(i), type.getContentType(), element, child);
      }
      return;
    }
    if (!node.isObject()) {
      return;
    }
    if (type.isMapLikeType()) {
      if (type.getContentType() != null && type.getContentType().getRawClass() != Object.class) {
        AnnotatedType element = typeArgument(annotated, 1);
        node.properties()
            .forEach(
                entry -> {
                  String child = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
                  requireElement(entry.getValue(), type.getContentType(), element, child);
                  validatePresence(entry.getValue(), type.getContentType(), element, child);
                });
      }
      return;
    }
    Class<?> raw = subtype(type.getRawClass(), node);
    if (raw.getPackageName().startsWith("java.")
        || raw.isInterface()
        || JsonNode.class.isAssignableFrom(raw)) {
      return;
    }
    for (Property property : metadata.computeIfAbsent(raw, this::introspect)) {
      String child = path.isEmpty() ? property.name() : path + "." + property.name();
      JsonNode childNode = node.get(property.name());
      // An explicitly optional property may be omitted even if its supplied value cannot be null.
      if (!property.nullable() && (childNode == null ? !property.optional() : childNode.isNull())) {
        throw required(child);
      }
      validatePresence(childNode, property.type(), property.annotated(), child);
    }
  }

  private static Class<?> subtype(Class<?> raw, JsonNode node) {
    JsonTypeInfo info = raw.getAnnotation(JsonTypeInfo.class);
    JsonSubTypes subtypes = raw.getAnnotation(JsonSubTypes.class);
    if (info != null
        && info.use() == JsonTypeInfo.Id.NAME
        && info.include() == JsonTypeInfo.As.PROPERTY
        && subtypes != null) {
      JsonNode discriminator = node.get(info.property());
      if (discriminator != null && discriminator.isString()) {
        for (JsonSubTypes.Type candidate : subtypes.value()) {
          if (candidate.name().equals(discriminator.asString())) {
            return candidate.value();
          }
        }
      }
    }
    return raw;
  }

  private List<Property> introspect(Class<?> type) {
    ObjectMapper mapper = getMapper();
    JavaType javaType = mapper.constructType(type);
    var introspector = mapper.deserializationConfig().classIntrospectorInstance();
    BeanDescription bean =
        introspector.introspectForDeserialization(
            javaType, introspector.introspectClassAnnotations(javaType));
    List<Property> properties = new ArrayList<>();
    for (BeanPropertyDefinition property : bean.findProperties()) {
      if (!property.couldDeserialize()) {
        continue;
      }
      AnnotatedField field = property.getField();
      JavaType declared = field == null ? property.getPrimaryType() : field.getType();
      AnnotatedType annotated = annotatedType(property);
      properties.add(
          new Property(
              property.getName(),
              !declared.isPrimitive()
                  && annotated != null
                  && annotated.isAnnotationPresent(Nullable.class),
              Boolean.FALSE.equals(property.getMetadata().getRequired()),
              declared,
              annotated));
    }
    return List.copyOf(properties);
  }

  // 与 TsContractGenerator 一致，只从字段或 record 组件的类型注解读取。
  private static @Nullable AnnotatedType annotatedType(BeanPropertyDefinition property) {
    AnnotatedField field = property.getField();
    if (field != null && field.getAnnotated() instanceof Field reflected) {
      return reflected.getAnnotatedType();
    }
    AnnotatedParameter parameter = property.getConstructorParameter();
    if (parameter != null && parameter.getDeclaringClass().isRecord()) {
      for (RecordComponent component : parameter.getDeclaringClass().getRecordComponents()) {
        if (component.getName().equals(property.getInternalName())) {
          return component.getAnnotatedType();
        }
      }
    }
    return null;
  }

  private static @Nullable AnnotatedType typeArgument(@Nullable AnnotatedType type, int index) {
    if (type instanceof AnnotatedParameterizedType parameterized) {
      AnnotatedType[] arguments = parameterized.getAnnotatedActualTypeArguments();
      return index < arguments.length ? arguments[index] : null;
    }
    return null;
  }

  private static void requireElement(
      JsonNode value, JavaType type, @Nullable AnnotatedType annotated, String path) {
    if (value.isNull()
        && type.getRawClass() != Object.class
        && (annotated == null || !annotated.isAnnotationPresent(Nullable.class))) {
      throw required(path);
    }
  }

  private static ResponseStatusException required(String path) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, path + " is required");
  }

  private record Property(
      String name,
      boolean nullable,
      boolean optional,
      JavaType type,
      @Nullable AnnotatedType annotated) {}

  private static final class BodyTooLargeException extends IOException {
    BodyTooLargeException() {
      super("request body is too large");
    }
  }

  /** 有界流包装：严格限制最多从底层流读取 {@code maxBytes + 1} 字节，越界瞬间中断解析而不读完整流。 */
  private static final class BoundedInputStream extends FilterInputStream {

    private final long maxBytes;
    private long bytesRead;

    BoundedInputStream(InputStream in, long maxBytes) {
      super(in);
      this.maxBytes = maxBytes;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int count = read(one, 0, 1);
      return count == -1 ? -1 : (one[0] & 0xFF);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      if (length == 0) {
        return 0;
      }
      long remaining = maxBytes - bytesRead;
      if (remaining <= 0) {
        int extra = in.read(buffer, offset, 1);
        if (extra > 0) {
          bytesRead += extra;
          throw new BodyTooLargeException();
        }
        return extra;
      }
      int allowed = (int) Math.min(length, remaining + 1);
      int count = in.read(buffer, offset, allowed);
      if (count > 0) {
        bytesRead += count;
        if (bytesRead > maxBytes) {
          throw new BodyTooLargeException();
        }
      }
      return count;
    }
  }
}
