package com.example.shortener.api;

import com.example.shortener.links.BlockRecord;
import com.example.shortener.links.KeyBlocks;
import com.example.shortener.links.LinkBlocks;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/** What operators get back, from an action as well as from a lookup. */
final class BlockResponses {

    private BlockResponses() {
    }

    @Schema(name = "LinkBlocks", description = "The blocks that apply to a link, and its records. The link is blocked "
            + "if `linkBlocked` or `keyBlocked` is true.")
    record LinkBlocksResponse(
            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 3, maxLength = 32,
                    pattern = OpenApiConfig.CODE_PATTERN, example = "1002", description = "The link's code.")
            String code,

            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 100,
                    pattern = OpenApiConfig.KEY_NAME_PATTERN, example = "marketing",
                    description = "The name of the API key that owns the link.")
            String keyName,

            @Schema(requiredMode = RequiredMode.REQUIRED, example = "blocked",
                    allowableValues = {"active", "expired", "deleted", "blocked"},
                    description = "The link's status, as its owner sees it. A deleted link shows `deleted` even if it "
                            + "is also blocked.")
            String status,

            @Schema(requiredMode = RequiredMode.REQUIRED, description = "Whether the link itself has a block.")
            boolean linkBlocked,

            @Schema(requiredMode = RequiredMode.REQUIRED,
                    description = "Whether the API key that owns the link is blocked.")
            boolean keyBlocked,

            @ArraySchema(arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED,
                    description = "Every recorded block and unblock of this link, newest first. Actions on the owning "
                            + "key are not included; look up the key to see them."))
            List<BlockRecordResponse> records) {

        static LinkBlocksResponse of(LinkBlocks link) {
            return new LinkBlocksResponse(link.code(), link.keyName(), lowerCase(link.state()), link.linkBlocked(),
                    link.keyBlocked(), toResponses(link.records()));
        }
    }

    @Schema(name = "KeyBlocks", description = "Whether an API key is blocked, and its records.")
    record KeyBlocksResponse(
            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 100,
                    pattern = OpenApiConfig.KEY_NAME_PATTERN, example = "marketing",
                    description = "The API key's configured name.")
            String name,

            @Schema(requiredMode = RequiredMode.REQUIRED,
                    description = "Whether the key is blocked, and with it every link it has created or creates later.")
            boolean blocked,

            @ArraySchema(arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED,
                    description = "Every recorded block and unblock of this key, newest first. Actions on its "
                            + "individual links are not included."))
            List<BlockRecordResponse> records) {

        static KeyBlocksResponse of(KeyBlocks key) {
            return new KeyBlocksResponse(key.name(), key.blocked(), toResponses(key.records()));
        }
    }

    @Schema(name = "BlockRecord", description = "One successful block or unblock. Its target is the link or key that "
            + "the record is listed under. Records are kept after a block is removed.")
    record BlockRecordResponse(
            @Schema(requiredMode = RequiredMode.REQUIRED, allowableValues = {"block", "unblock"},
                    description = "What the operator did.")
            String action,

            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 100,
                    pattern = OpenApiConfig.KEY_NAME_PATTERN, example = "alex",
                    description = "The name of the operator key that was used.")
            String operator,

            @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 500, pattern = "\\S",
                    example = "Phishing page, report 4711", description = "The reason that the operator gave.")
            String reason,

            @Schema(requiredMode = RequiredMode.REQUIRED, format = "date-time",
                    example = "2030-02-01T14:05:00.123456Z", description = "When the action was taken, in UTC.")
            Instant recordedAt,

            @Schema(requiredMode = RequiredMode.REQUIRED,
                    description = "Whether the action added or removed a block. False if the target was already "
                            + "blocked, or already had no block of this kind.")
            boolean changed) {
    }

    private static List<BlockRecordResponse> toResponses(List<BlockRecord> records) {
        return records.stream()
                .map(record -> new BlockRecordResponse(lowerCase(record.action()), record.operatorName(),
                        record.reason(), record.recordedAt(), record.changed()))
                .toList();
    }

    private static String lowerCase(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
