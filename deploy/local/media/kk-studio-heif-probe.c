#include <libheif/heif.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static const char *read_mime(const char *path) {
    uint8_t header[64];
    FILE *input = fopen(path, "rb");
    if (!input) {
        return NULL;
    }
    size_t length = fread(header, 1, sizeof(header), input);
    int failed = ferror(input);
    fclose(input);
    return failed ? NULL : heif_get_file_mime_type(header, (int)length);
}

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "--help") == 0) {
        puts("Usage: kk-studio-heif-probe /absolute/path");
        return EXIT_SUCCESS;
    }
    if (argc != 2 || argv[1][0] != '/') {
        fputs("kk-studio-heif-probe requires one absolute file path\n", stderr);
        return EXIT_FAILURE;
    }
    const char *mime = read_mime(argv[1]);
    if (!mime || (strcmp(mime, "image/heic") != 0 && strcmp(mime, "image/heif") != 0)) {
        fputs("not a static HEIC or HEIF image\n", stderr);
        return EXIT_FAILURE;
    }

    struct heif_context *context = heif_context_alloc();
    if (!context) {
        fputs("cannot allocate HEIF context\n", stderr);
        return EXIT_FAILURE;
    }
    struct heif_image_handle *primary = NULL;
    int result = EXIT_FAILURE;
    struct heif_error error = heif_context_read_from_file(context, argv[1], NULL);
    if (error.code == heif_error_Ok) {
        error = heif_context_get_primary_image_handle(context, &primary);
    }
    if (error.code != heif_error_Ok) {
        fprintf(stderr, "cannot read HEIF primary image: %s\n", error.message);
    } else {
        // The handle exposes display dimensions without invoking a codec.
        int width = heif_image_handle_get_width(primary);
        int height = heif_image_handle_get_height(primary);
        if (width > 0 && height > 0) {
            result = printf("%s %d %d\n", mime, width, height) >= 0 && fflush(stdout) == 0
                ? EXIT_SUCCESS : EXIT_FAILURE;
        } else {
            fputs("invalid HEIF primary image dimensions\n", stderr);
        }
    }
    if (primary) {
        heif_image_handle_release(primary);
    }
    heif_context_free(context);
    return result;
}
