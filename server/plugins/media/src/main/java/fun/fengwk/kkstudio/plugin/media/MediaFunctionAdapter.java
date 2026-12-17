package fun.fengwk.kkstudio.plugin.media;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionResourceStream;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonNumber;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;

import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 基础媒体处理 Canvas Function 适配器，提供本地无模型依赖的图像裁剪（{@code image.crop}）能力。 */
public class MediaFunctionAdapter implements CanvasFunctionAdapter {

  public static final String FUNCTION_NAME = "image.crop";

  static final int MAX_DECODED_DIMENSION = 16_384;
  static final long MAX_DECODED_PIXELS = 40_000_000L;

  private static final JsonObject ARGS_SCHEMA =
      CanvasJson.parseObject(
          """
          {
            "type": "object",
            "description": "Image crop parameters",
            "additionalProperties": false,
            "properties": {
              "source": {
                "type": "resourceReference",
                "description": "Source image reference"
              },
              "x": {
                "type": "integer",
                "description": "X coordinate of crop area top-left corner",
                "minimum": 0,
                "default": 0
              },
              "y": {
                "type": "integer",
                "description": "Y coordinate of crop area top-left corner",
                "minimum": 0,
                "default": 0
              },
              "width": {
                "type": "integer",
                "description": "Width of cropped rectangle",
                "minimum": 1
              },
              "height": {
                "type": "integer",
                "description": "Height of cropped rectangle",
                "minimum": 1
              }
            },
            "required": [
              "source",
              "width",
              "height"
            ]
          }
          """);

  private static final CanvasFunctionReferencePolicy REFERENCE_POLICY =
      new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 1, Map.of());

  private static final CanvasFunctionDefinition IMAGE_CROP_DEFINITION =
      CanvasFunctionDefinition.of(
          FUNCTION_NAME,
          "Crop a rectangular region from an input image",
          ARGS_SCHEMA,
          CanvasResourceKind.IMAGE,
          REFERENCE_POLICY);

  private static final List<CanvasFunctionDefinition> DEFINITIONS = List.of(IMAGE_CROP_DEFINITION);

  @Override
  public List<CanvasFunctionDefinition> functions() {
    return DEFINITIONS;
  }

  @Override
  public boolean enabled() {
    return true;
  }

  @Override
  public String unavailableReason() {
    return null;
  }

  @Override
  public void preflight(CanvasFunctionFrozenRun run) {
    Objects.requireNonNull(run, "run");
    List<CanvasFunctionFrozenReference> manifest = run.manifest();
    if (manifest == null || manifest.size() != 1) {
      throw new IllegalArgumentException("image.crop requires exactly one input image reference");
    }
    CanvasFunctionFrozenReference reference = manifest.get(0);
    if (reference.kind() != CanvasResourceKind.IMAGE) {
      throw new IllegalArgumentException("image.crop input reference must be an IMAGE");
    }
    if (reference.width() == null || reference.height() == null) {
      throw new IllegalArgumentException("source image dimensions must be present in frozen facts");
    }
    CropRectangle rect = CropRectangle.from(run.args());
    if ((long) rect.x() + rect.width() > reference.width()
        || (long) rect.y() + rect.height() > reference.height()) {
      throw new IllegalArgumentException(
          String.format(
              "crop rectangle [x=%d, y=%d, width=%d, height=%d] exceeds source image dimensions [width=%d, height=%d]",
              rect.x(),
              rect.y(),
              rect.width(),
              rect.height(),
              reference.width(),
              reference.height()));
    }
  }

  @Override
  public void submit(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    // image.crop is an in-process, model-free computation executed directly in execute() via
    // standard JDK ImageIO.
    // There is no external service, remote queue, or asynchronous worker to submit to.
    // The Runtime persists the SUBMITTING -> SUBMITTED lifecycle transitions around this
    // invocation.
    // A local, deterministic crop has no resumable external state, so it must not checkpoint.
  }

  @Override
  public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(run, "run");
    preflight(run);

    CropRectangle rect = CropRectangle.from(run.args());
    BufferedImage sourceImage = decodeSource(context, run.manifest().get(0));
    requireWithinDecodedBounds(rect, sourceImage);
    byte[] cropped = encodePng(crop(sourceImage, rect));

    if (!context.isRunning()) {
      throw new IllegalStateException("Execution is no longer running");
    }

    UUID materializedId =
        context.materializeOutput(run.output(0), new ByteArrayInputStream(cropped));
    return List.of(materializedId);
  }

  /** 解码冻结引用的原始流：先通过 ImageReader 读取头部宽高并校验单边与总像素上限，通过后才解码完整栅格。 */
  private static BufferedImage decodeSource(
      CanvasFunctionExecutionContext context, CanvasFunctionFrozenReference reference) {
    BufferedImage sourceImage;
    try (CanvasFunctionResourceStream stream = context.openOriginal(reference);
        ImageInputStream imageStream = ImageIO.createImageInputStream(stream.content())) {
      if (imageStream == null) {
        throw new IllegalStateException("Failed to create ImageInputStream for source image");
      }
      Iterator<ImageReader> readers = ImageIO.getImageReaders(imageStream);
      if (!readers.hasNext()) {
        throw new IllegalArgumentException(
            "Failed to decode source image: unsupported format or corrupt data");
      }
      ImageReader reader = readers.next();
      try {
        reader.setInput(imageStream, true, true);
        int headerWidth;
        int headerHeight;
        try {
          headerWidth = reader.getWidth(0);
          headerHeight = reader.getHeight(0);
        } catch (IIOException | EOFException | RuntimeException exception) {
          throw new IllegalArgumentException(
              "Failed to decode source image: unsupported format or corrupt data", exception);
        }
        validateDecodedDimensions(headerWidth, headerHeight);
        try {
          sourceImage = reader.read(0);
        } catch (IIOException | EOFException | RuntimeException exception) {
          throw new IllegalArgumentException(
              "Failed to decode source image: unsupported format or corrupt data", exception);
        }
        if (sourceImage != null) {
          validateDecodedDimensions(sourceImage.getWidth(), sourceImage.getHeight());
        }
      } finally {
        reader.dispose();
      }
    } catch (IOException exception) {
      throw new IllegalStateException("Failed to read source image stream", exception);
    }
    if (sourceImage == null) {
      throw new IllegalArgumentException(
          "Failed to decode source image: unsupported format or corrupt data");
    }
    return sourceImage;
  }

  private static void validateDecodedDimensions(int width, int height) {
    long pixels = (long) width * height;
    if (width <= 0
        || height <= 0
        || width > MAX_DECODED_DIMENSION
        || height > MAX_DECODED_DIMENSION
        || pixels > MAX_DECODED_PIXELS) {
      throw new IllegalArgumentException(
          String.format(
              "source image dimensions [width=%d, height=%d] exceed decode limits [maxDimension=%d, maxPixels=%d]",
              width, height, MAX_DECODED_DIMENSION, MAX_DECODED_PIXELS));
    }
  }

  /** 解码后的真实尺寸可能与冻结事实不同，因此按解码结果用 long 算术再拒绝一次越界矩形。 */
  static void requireWithinDecodedBounds(CropRectangle rect, BufferedImage sourceImage) {
    if ((long) rect.x() + rect.width() > sourceImage.getWidth()
        || (long) rect.y() + rect.height() > sourceImage.getHeight()) {
      throw new IllegalArgumentException(
          String.format(
              "crop rectangle [x=%d, y=%d, width=%d, height=%d] exceeds decoded image dimensions [width=%d, height=%d]",
              rect.x(),
              rect.y(),
              rect.width(),
              rect.height(),
              sourceImage.getWidth(),
              sourceImage.getHeight()));
    }
  }

  /** 保留源图 alpha：有 alpha 的源图裁出 ARGB，其余裁出 RGB。 */
  private static BufferedImage crop(BufferedImage sourceImage, CropRectangle rect) {
    int imageType =
        sourceImage.getColorModel().hasAlpha()
            ? BufferedImage.TYPE_INT_ARGB
            : BufferedImage.TYPE_INT_RGB;
    BufferedImage croppedImage = new BufferedImage(rect.width(), rect.height(), imageType);
    Graphics2D graphics = croppedImage.createGraphics();
    try {
      graphics.drawImage(
          sourceImage,
          0,
          0,
          rect.width(),
          rect.height(),
          rect.x(),
          rect.y(),
          rect.x() + rect.width(),
          rect.y() + rect.height(),
          null);
    } finally {
      graphics.dispose();
    }
    return croppedImage;
  }

  private static byte[] encodePng(BufferedImage image) {
    ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
    try {
      if (!ImageIO.write(image, "PNG", outputStream)) {
        throw new IllegalStateException("No PNG ImageWriter found");
      }
    } catch (IOException exception) {
      throw new IllegalStateException("Failed to encode cropped image as PNG", exception);
    }
    return outputStream.toByteArray();
  }

  @Override
  public void cancel(CanvasFunctionFrozenRun run) {
    // image.crop executes in-process and has no external task to cancel.
  }

  record CropRectangle(int x, int y, int width, int height) {

    static CropRectangle from(JsonObject args) {
      Objects.requireNonNull(args, "args");
      int x = extractInt(args, "x", 0, false);
      int y = extractInt(args, "y", 0, false);
      int width = extractInt(args, "width", null, true);
      int height = extractInt(args, "height", null, true);
      return new CropRectangle(x, y, width, height);
    }

    private static int extractInt(
        JsonObject args, String key, Integer defaultValue, boolean positive) {
      CanvasJson json = args.values().get(key);
      if (json == null) {
        if (defaultValue != null) {
          return defaultValue;
        }
        throw new IllegalArgumentException("missing required argument: " + key);
      }
      if (!(json instanceof JsonNumber number)) {
        throw new IllegalArgumentException("argument " + key + " must be an integer");
      }
      try {
        int value = number.value().intValueExact();
        if (positive && value < 1) {
          throw new IllegalArgumentException("argument " + key + " must be >= 1");
        }
        if (!positive && value < 0) {
          throw new IllegalArgumentException("argument " + key + " must be >= 0");
        }
        return value;
      } catch (ArithmeticException exception) {
        throw new IllegalArgumentException("argument " + key + " must be an integer");
      }
    }
  }
}
