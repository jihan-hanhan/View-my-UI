package com.viewmyui.core.manifest;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 读 {@code manifest.json}。对缺失字段一律给默认值——
 * manifest 是给人看/给工具产的中间产物，不该因为少一个 meta 字段就拒绝加载。
 *
 * <p>同时支持 schema v1（1.20.1：只有 {@code blit}）、
 * v2（1.21.1：多了 {@code sprite} / {@code scaling}）、
 * v3（当前：{@link BlitNode} 加 tint / blend，顶层升级为多态 {@link Scene}）。
 *
 * <p>这正是「同一份编辑器服务两代游戏」的关键：v1 的节点读出来就是白色、stretch 的普通 blit。
 */
public final class ManifestReader {

    private ManifestReader() {
    }

    public static UiManifest read(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static UiManifest parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        int schemaVersion = optInt(root, "schemaVersion", 1);
        UiManifest.Meta meta = readMeta(root.getAsJsonObject("meta"));

        // 新写法 scenes（多态）和旧写法 screens 都接受
        JsonArray sceneArray = root.has("scenes") && root.get("scenes").isJsonArray()
                ? root.getAsJsonArray("scenes")
                : root.has("screens") ? root.getAsJsonArray("screens") : null;

        List<Scene> scenes = new ArrayList<>();
        if (sceneArray != null) {
            for (JsonElement element : sceneArray) {
                Scene scene = readScene(element.getAsJsonObject(), meta.guiScale(), schemaVersion);
                if (scene != null) {
                    scenes.add(scene);
                }
            }
        }
        return new UiManifest(schemaVersion, meta, scenes);
    }

    private static UiManifest.Meta readMeta(JsonObject meta) {
        if (meta == null) {
            return new UiManifest.Meta("unknown", "unknown", null, 0, "unknown");
        }
        return new UiManifest.Meta(
                optString(meta, "minecraft", "unknown"),
                optString(meta, "loader", "unknown"),
                meta.has("modId") ? meta.get("modId").getAsString() : null,
                optDouble(meta, "guiScale", 0),
                optString(meta, "capturedFrom", "unknown"));
    }

    /**
     * 读一个 scene 元素。缺省 {@code kind} 视为 {@code "screen"}；
     * 未知 kind（如未来的 "model"）跳过并打 debug 日志（暂没有日志，静默跳过即可）。
     */
    private static Scene readScene(JsonObject scene, double guiScale, int schemaVersion) {
        String kind = optString(scene, "kind", ScreenScene.KIND);
        if (!ScreenScene.KIND.equals(kind)) {
            // 未来 Scene 类型会在这里各自分发
            return null;
        }
        return readScreenScene(scene, guiScale, schemaVersion);
    }

    private static ScreenScene readScreenScene(JsonObject screen, double guiScale, int schemaVersion) {
        List<BlitNode> nodes = new ArrayList<>();
        JsonArray nodeArray = screen.getAsJsonArray("nodes");
        if (nodeArray != null) {
            int index = 0;
            for (JsonElement element : nodeArray) {
                BlitNode node = readNode(element.getAsJsonObject(), index++, schemaVersion);
                if (node != null) {
                    nodes.add(node);
                }
            }
        }
        return new ScreenScene(
                optString(screen, "id", "capture"),
                optString(screen, "title", "capture"),
                optInt(screen, "width", 0),
                optInt(screen, "height", 0),
                guiScale,
                nodes);
    }

    /**
     * 认两种节点：
     * <ul>
     *   <li>{@code blit}：纹理 + src + dst；</li>
     *   <li>{@code sprite}：按约定路径 {@code <ns>:textures/gui/sprites/<path>} 解析成纹理，
     *       src 是整张图，{@code scaling} 描述缩放语义。</li>
     * </ul>
     * 无法还原的节点（缺 dst 等）跳过。文字/物品等占位节点留到后续版本。
     *
     * <p>v3 起额外读 tint / blend；v1/v2 的 JSON 缺这些字段时用默认值（纯白 + normal）。
     */
    private static BlitNode readNode(JsonObject node, int index, int schemaVersion) {
        String type = optString(node, "type", "blit");
        boolean sprite = "sprite".equals(type);
        if (!sprite && !"blit".equals(type)) {
            return null;
        }

        String texture = optString(node, "texture", "");
        if (texture.isEmpty() && sprite) {
            String id = optString(node, "sprite", "");
            if (id.isEmpty()) {
                return null;
            }
            texture = spriteTexture(id);
        }
        if (texture.isEmpty()) {
            return null;
        }

        int[] dst = intArray(node.getAsJsonArray("dst"), 4);
        if (dst == null) {
            return null;
        }
        int[] src = intArray(node.getAsJsonArray("src"), 4);
        if (src == null) {
            // 精灵图没有显式 src 时按整张图处理；具体尺寸编辑器读到图后再兜底
            src = new int[]{0, 0, dst[2], dst[3]};
        }

        int tint = optTint(node.get("tint"));
        String blend = optBlend(node.get("blend"));

        return new BlitNode(texture,
                src[0], src[1], src[2], src[3],
                dst[0], dst[1], dst[2], dst[3],
                optInt(node, "z", index),
                readScaling(node.getAsJsonObject("scaling")),
                tint,
                blend);
    }

    /**
     * tint 接受三种写法：
     * <ul>
     *   <li>缺省 → {@code 0xFFFFFFFF}（不染色）；</li>
     *   <li>字符串 {@code "#RRGGBB"} 或 {@code "#AARRGGBB"}；</li>
     *   <li>整数（JSON number，直接当 ARGB int）；</li>
     *   <li>数组 {@code [r, g, b]} 或 {@code [r, g, b, a]}，0~255。</li>
     * </ul>
     */
    private static int optTint(JsonElement tintElement) {
        if (tintElement == null || tintElement.isJsonNull()) {
            return BlitNode.NO_TINT;
        }
        if (tintElement.isJsonPrimitive()) {
            if (tintElement.getAsJsonPrimitive().isNumber()) {
                return tintElement.getAsInt();
            }
            String s = tintElement.getAsString().trim();
            try {
                if (s.startsWith("#")) {
                    String hex = s.substring(1);
                    if (hex.length() == 6) {
                        return 0xFF000000 | Integer.parseInt(hex, 16);
                    }
                    if (hex.length() == 8) {
                        return (int) Long.parseLong(hex, 16);
                    }
                }
                // 纯数字字符串也按 int 解析
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return BlitNode.NO_TINT;
            }
        }
        if (tintElement.isJsonArray()) {
            JsonArray arr = tintElement.getAsJsonArray();
            if (arr.size() >= 3 && arr.size() <= 4) {
                int r = clamp(arr.get(0).getAsInt(), 0, 255);
                int g = clamp(arr.get(1).getAsInt(), 0, 255);
                int b = clamp(arr.get(2).getAsInt(), 0, 255);
                int a = arr.size() == 4 ? clamp(arr.get(3).getAsInt(), 0, 255) : 255;
                return (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        return BlitNode.NO_TINT;
    }

    private static String optBlend(JsonElement blendElement) {
        if (blendElement == null || blendElement.isJsonNull()) {
            return BlitNode.DEFAULT_BLEND;
        }
        String value = blendElement.getAsString();
        // 未来这里可以校验枚举值
        return value;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 1.21.1 精灵图的约定路径：{@code minecraft:widget/button} →
     * {@code minecraft:textures/gui/sprites/widget/button}（PackResolver 会补 {@code .png}）。
     */
    private static String spriteTexture(String sprite) {
        int colon = sprite.indexOf(':');
        String namespace = colon >= 0 ? sprite.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? sprite.substring(colon + 1) : sprite;
        return namespace + ":textures/gui/sprites/" + path;
    }

    private static GuiScaling readScaling(JsonObject scaling) {
        if (scaling == null) {
            return GuiScaling.STRETCH;
        }
        String type = optString(scaling, "type", "stretch");
        if ("nine_slice".equals(type)) {
            int[] border = intArray(scaling.getAsJsonArray("border"), 4);
            if (border == null) {
                border = new int[]{0, 0, 0, 0};
            }
            return new GuiScaling(GuiScaling.Type.NINE_SLICE,
                    border[0], border[1], border[2], border[3],
                    optBoolean(scaling, "stretchInner", true));
        }
        if ("tile".equals(type)) {
            return new GuiScaling(GuiScaling.Type.TILE, 0, 0, 0, 0, true);
        }
        return GuiScaling.STRETCH;
    }

    private static int[] intArray(JsonArray array, int size) {
        if (array == null || array.size() < size) {
            return null;
        }
        int[] values = new int[size];
        for (int i = 0; i < size; i++) {
            values[i] = array.get(i).getAsInt();
        }
        return values;
    }

    private static int optInt(JsonObject object, String name, int fallback) {
        JsonElement element = object.get(name);
        return element == null || element.isJsonNull() ? fallback : element.getAsInt();
    }

    private static double optDouble(JsonObject object, String name, double fallback) {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsDouble();
        } catch (NumberFormatException | UnsupportedOperationException e) {
            return fallback;
        }
    }

    private static boolean optBoolean(JsonObject object, String name, boolean fallback) {
        JsonElement element = object.get(name);
        return element == null || element.isJsonNull() ? fallback : element.getAsBoolean();
    }

    private static String optString(JsonObject object, String name, String fallback) {
        JsonElement element = object.get(name);
        return element == null || element.isJsonNull() ? fallback : element.getAsString();
    }
}
