package com.bu.management.service;

import com.bu.management.entity.AiArtifact;
import com.bu.management.entity.AiBrief;
import com.bu.management.entity.AiInvocation;
import com.bu.management.plugin.support.ToolArgs;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.util.StringUtils;

/** 夜间工具回放和编排完成判定共用同一份原始回执及业务核对。 */
public record NightWriteReceipt(String message, boolean error, JsonNode originalArgs, JsonNode result) {

    private static final Pattern ARTIFACT = Pattern.compile(
            "^制品已入评审队列（id=([1-9][0-9]{0,18})，kind=([A-Z_]+)，状态 [A-Z_]+）$");
    private static final Pattern BRIEF = Pattern.compile(
            "^晨报已保存（id=([1-9][0-9]{0,18})，日期 (\\d{4}-\\d{2}-\\d{2})）$");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    public static NightWriteReceipt read(AiInvocation source, ObjectMapper mapper) {
        if (source == null || !StringUtils.hasText(source.getResultJson())) {
            return null;
        }
        try {
            JsonNode result = mapper.readTree(source.getResultJson());
            if (result == null || !result.isObject() || !result.path("isError").isBoolean()
                    || !result.path("content").isTextual()) {
                return null;
            }
            boolean error = result.path("isError").asBoolean();
            JsonNode args = !error && StringUtils.hasText(source.getArgsJson())
                    ? mapper.readTree(source.getArgsJson()) : null;
            if (!error && (args == null || !args.isObject())) {
                return null;
            }
            return new NightWriteReceipt(result.path("content").textValue(), error, args, result);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    public Long confirmedArtifact(Long owner, Long project, Function<Long, AiArtifact> find) {
        if (error || !matchesProject(project)) {
            return null;
        }
        var receipt = ARTIFACT.matcher(message);
        if (!receipt.matches()) {
            return null;
        }
        try {
            Long id = Long.valueOf(receipt.group(1));
            String kind = AiArtifactService.normalizeKind(ToolArgs.text(originalArgs, "kind"));
            String title = AiArtifactService.normalizeTitle(ToolArgs.text(originalArgs, "title"));
            String content = ToolArgs.text(originalArgs, "content");
            AiArtifact artifact = find.apply(id);
            return artifact != null && id.equals(artifact.getId())
                    && owner != null && owner.equals(artifact.getOwnerUserId())
                    && project.equals(artifact.getProjectId())
                    && kind.equals(receipt.group(2)) && kind.equals(artifact.getKind())
                    && title.equals(artifact.getTitle())
                    && StringUtils.hasText(content) && content.equals(artifact.getContent())
                    ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public record ApprovedBriefWrite(Long briefId, String contentSha256) {
    }

    public ApprovedBriefWrite confirmedBrief(Long owner, Long project, LocalDate approvedDate,
                                             Function<Long, AiBrief> find) {
        if (error || !matchesProject(project) || approvedDate == null) {
            return null;
        }
        var receipt = BRIEF.matcher(message);
        if (!receipt.matches() || !approvedDate.toString().equals(receipt.group(2))) {
            return null;
        }
        String originalDate = ToolArgs.text(originalArgs, "briefDate");
        if (StringUtils.hasText(originalDate) && !approvedDate.toString().equals(originalDate.strip())) {
            return null;
        }
        String hash;
        JsonNode savedHash = result.get("contentSha256");
        if (savedHash == null) {
            // 老回执只记行 ID；独立于此次请求，从 canonical 源调用的原正文取得版本。
            String content = ToolArgs.text(originalArgs, "content");
            if (!StringUtils.hasText(content)) {
                return null;
            }
            hash = ProjectBriefService.contentSha256(content);
        } else {
            if (!savedHash.isTextual() || !SHA256.matcher(savedHash.textValue()).matches()) {
                return null;
            }
            hash = savedHash.textValue().toLowerCase(Locale.ROOT);
        }
        Long id;
        try {
            id = Long.valueOf(receipt.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
        AiBrief brief = find.apply(id);
        return brief != null && id.equals(brief.getId())
                && owner != null && owner.equals(brief.getUserId())
                && project.equals(brief.getProjectId()) && approvedDate.equals(brief.getBriefDate())
                && hash.equals(ProjectBriefService.contentSha256(brief.getContent()))
                ? new ApprovedBriefWrite(id, hash) : null;
    }

    private boolean matchesProject(Long project) {
        return project != null && project > 0
                && Objects.equals(project, originalArgs.path("projectId").asLong(0));
    }
}
