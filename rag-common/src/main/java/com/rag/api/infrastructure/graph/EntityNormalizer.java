package com.rag.api.infrastructure.graph;

import java.util.Locale;

/**
 * 知识图谱实体名称归一化与多租户 UID 生成工具。
 * 所有节点/边 UID 均内嵌 {tenantId}:{kbId}: 前缀，从存储层杜绝跨租户冲突。
 */
public final class EntityNormalizer {

    private static final int MAX_NAME_LEN = 128;
    private static final int MAX_REL_TYPE_LEN = 64;

    private EntityNormalizer() {
    }

    /**
     * 归一化实体名：trim → 全角转半角 → 连续空白折单空格 → 英文小写。
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        boolean prevSpace = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            // 全角空格转为半角空格
            if (c == '\u3000') {
                c = ' ';
            } else if (c >= '\uFF01' && c <= '\uFF5E') {
                // 全角 ASCII 转半角
                c = (char) (c - 0xFEE0);
            }
            if (Character.isWhitespace(c)) {
                if (!prevSpace && !sb.isEmpty()) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        String s = sb.toString().trim().toLowerCase(Locale.ROOT);
        if (s.length() > MAX_NAME_LEN) {
            s = s.substring(0, MAX_NAME_LEN).trim();
        }
        return s;
    }

    public static String cleanDisplayName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace('\u3000', ' ').replaceAll("\\s+", " ").trim();
        return s.length() > MAX_NAME_LEN ? s.substring(0, MAX_NAME_LEN).trim() : s;
    }

    public static String cleanRelationType(String raw) {
        if (raw == null) {
            return "关联";
        }
        String s = raw.replace('\u3000', ' ').replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) {
            return "关联";
        }
        return s.length() > MAX_REL_TYPE_LEN ? s.substring(0, MAX_REL_TYPE_LEN).trim() : s;
    }

    public static String entityUid(String tenantId, long kbId, String normalizedName) {
        return tenantId + ":" + kbId + ":" + normalizedName;
    }

    public static String chunkUid(String tenantId, long kbId, long chunkId) {
        return tenantId + ":" + kbId + ":c:" + chunkId;
    }

    public static String relationUid(String sourceUid, String relationType, String targetUid) {
        return sourceUid + "|" + relationType + "|" + targetUid;
    }
}
