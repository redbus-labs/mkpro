package com.mkpro.api.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mkpro.api.model.CanonicalDtos;
import com.mkpro.infra.computer.ComputerSafetyPolicy;
import com.mkpro.infra.computer.ScreenGridAnnotator;
import com.mkpro.infra.computer.VmDesktopSandbox;

import java.util.*;

/**
 * Bidirectional protocol bridge between Anthropic Computer Use ({@code computer_20250124} /
 * {@code computer_20241022}), OpenAI Responses Computer Use ({@code computer_use_preview}),
 * and mkPro's {@link VmDesktopSandbox} normalized {@code [0..1000]} coordinate system.
 *
 * <p>Also synthesizes clean JSON Schemas for {@link CanonicalDtos.ClientToolDefinition} so
 * {@link com.mkpro.api.engine.ClientYieldToolBridge} works seamlessly in {@code :passthrough} mode.
 */
public final class ComputerUseProtocolBridge {

    public static final String ANTHROPIC_COMPUTER_20250124 = "computer_20250124";
    public static final String ANTHROPIC_COMPUTER_20241022 = "computer_20241022";
    public static final String OPENAI_COMPUTER_USE_PREVIEW = "computer_use_preview";

    public static final int DEFAULT_DISPLAY_WIDTH = 1280;
    public static final int DEFAULT_DISPLAY_HEIGHT = 800;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ComputerUseProtocolBridge() {}

    // =========================================================================
    // 1. Tool Detection & Synthetic Schema Generation
    // =========================================================================

    public static boolean isAnthropicComputerTool(JsonNode toolNode) {
        if (toolNode == null || !toolNode.isObject()) return false;
        String type = toolNode.path("type").asText("").trim().toLowerCase(Locale.ROOT);
        return ANTHROPIC_COMPUTER_20250124.equals(type)
                || ANTHROPIC_COMPUTER_20241022.equals(type)
                || type.startsWith("computer_20");
    }

    public static boolean isOpenAiComputerTool(JsonNode toolNode) {
        if (toolNode == null || !toolNode.isObject()) return false;
        String type = toolNode.path("type").asText("").trim().toLowerCase(Locale.ROOT);
        return OPENAI_COMPUTER_USE_PREVIEW.equals(type);
    }

    public static boolean isComputerTool(JsonNode toolNode) {
        return isAnthropicComputerTool(toolNode) || isOpenAiComputerTool(toolNode);
    }

    public static boolean isOpenAiComputerToolName(String toolName) {
        if (toolName == null || toolName.isBlank()) return false;
        return OPENAI_COMPUTER_USE_PREVIEW.equalsIgnoreCase(toolName.trim());
    }

    /**
     * Converts an Anthropic {@code computer_20250124}/{@code computer_20241022} or OpenAI
     * {@code computer_use_preview} tool declaration into a {@link CanonicalDtos.ClientToolDefinition}
     * with a complete synthetic JSON Schema compatible with {@link com.mkpro.api.engine.ClientYieldToolBridge}.
     */
    public static CanonicalDtos.ClientToolDefinition toClientToolDefinition(JsonNode toolNode) {
        if (toolNode == null || !toolNode.isObject()) {
            return null;
        }
        if (isOpenAiComputerTool(toolNode)) {
            int width = toolNode.path("display_width").asInt(DEFAULT_DISPLAY_WIDTH);
            int height = toolNode.path("display_height").asInt(DEFAULT_DISPLAY_HEIGHT);
            String env = toolNode.path("environment").asText("linux");
            String name = toolNode.path("name").asText("").trim();
            if (name.isEmpty()) {
                name = OPENAI_COMPUTER_USE_PREVIEW;
            }
            String desc = "OpenAI computer_use_preview GUI control tool (environment=" + env
                    + ", display=" + width + "x" + height + " px).";
            return new CanonicalDtos.ClientToolDefinition(name, desc, buildOpenAiComputerSchemaJson());
        }

        // Anthropic computer_20250124 / computer_20241022
        int width = toolNode.path("display_width_px").asInt(DEFAULT_DISPLAY_WIDTH);
        int height = toolNode.path("display_height_px").asInt(DEFAULT_DISPLAY_HEIGHT);
        String name = toolNode.path("name").asText("").trim();
        if (name.isEmpty()) {
            name = "computer";
        }
        String type = toolNode.path("type").asText(ANTHROPIC_COMPUTER_20250124);
        String desc = "Anthropic " + type + " GUI control tool (display=" + width + "x" + height
                + " px). Supports screenshot, mouse click/move/drag, type, key, scroll, wait, and cursor_position.";
        return new CanonicalDtos.ClientToolDefinition(name, desc, buildAnthropicComputerSchemaJson());
    }

    public static String buildAnthropicComputerSchemaJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "The GUI action to perform.");
        ArrayNode actionEnum = action.putArray("enum");
        for (String a : List.of(
                "screenshot", "left_click", "double_click", "triple_click",
                "right_click", "middle_click", "mouse_move", "left_click_drag",
                "left_mouse_down", "left_mouse_up", "type", "key", "scroll",
                "wait", "cursor_position")) {
            actionEnum.add(a);
        }

        ObjectNode coord = props.putObject("coordinate");
        coord.put("type", "array");
        coord.put("description", "Target pixel coordinates [x, y] on the display.");
        coord.putObject("items").put("type", "integer");

        ObjectNode startCoord = props.putObject("start_coordinate");
        startCoord.put("type", "array");
        startCoord.put("description", "Starting pixel coordinates [x, y] for left_click_drag.");
        startCoord.putObject("items").put("type", "integer");

        props.putObject("text")
                .put("type", "string")
                .put("description", "Text to type (for action='type') or key/combo (for action='key').");

        ObjectNode scrollDir = props.putObject("scroll_direction");
        scrollDir.put("type", "string");
        scrollDir.put("description", "Scroll direction for action='scroll'.");
        ArrayNode dirEnum = scrollDir.putArray("enum");
        dirEnum.add("up").add("down").add("left").add("right");

        props.putObject("scroll_amount")
                .put("type", "integer")
                .put("description", "Number of scroll wheel clicks.");

        props.putObject("duration")
                .put("type", "number")
                .put("description", "Wait duration in seconds for action='wait'.");

        root.putArray("required").add("action");
        return root.toString();
    }

    public static String buildOpenAiComputerSchemaJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "object");
        ObjectNode props = root.putObject("properties");

        ObjectNode type = props.putObject("type");
        type.put("type", "string");
        type.put("description", "OpenAI computer action type.");
        ArrayNode typeEnum = type.putArray("enum");
        for (String t : List.of("click", "double_click", "drag", "move", "scroll", "type", "keypress", "wait", "screenshot")) {
            typeEnum.add(t);
        }

        props.putObject("x").put("type", "integer").put("description", "X pixel coordinate.");
        props.putObject("y").put("type", "integer").put("description", "Y pixel coordinate.");

        ObjectNode button = props.putObject("button");
        button.put("type", "string");
        button.put("description", "Mouse button for click.");
        button.putArray("enum").add("left").add("right").add("wheel").add("middle");

        props.putObject("scroll_x").put("type", "integer").put("description", "Horizontal scroll delta in pixels.");
        props.putObject("scroll_y").put("type", "integer").put("description", "Vertical scroll delta in pixels.");
        props.putObject("text").put("type", "string").put("description", "Text to type.");

        ObjectNode keys = props.putObject("keys");
        keys.put("type", "array");
        keys.put("description", "Key names to press simultaneously for keypress.");
        keys.putObject("items").put("type", "string");

        ObjectNode path = props.putObject("path");
        path.put("type", "array");
        path.put("description", "Sequence of {x, y} points for drag.");
        ObjectNode ptSchema = path.putObject("items");
        ptSchema.put("type", "object");
        ObjectNode ptProps = ptSchema.putObject("properties");
        ptProps.putObject("x").put("type", "integer");
        ptProps.putObject("y").put("type", "integer");

        props.putObject("duration_ms").put("type", "integer").put("description", "Duration in milliseconds for wait.");

        root.putArray("required").add("type");
        return root.toString();
    }

    // =========================================================================
    // 2. Coordinate Translation (Pixel <-> Normalized [0..1000])
    // =========================================================================

    public static int pixelToNormX(int px, int displayWidth) {
        int w = displayWidth > 0 ? displayWidth : DEFAULT_DISPLAY_WIDTH;
        return ScreenGridAnnotator.pixelToNormX(px, w);
    }

    public static int pixelToNormY(int py, int displayHeight) {
        int h = displayHeight > 0 ? displayHeight : DEFAULT_DISPLAY_HEIGHT;
        return ScreenGridAnnotator.pixelToNormY(py, h);
    }

    public static int normToPixelX(int normX, int displayWidth) {
        int w = displayWidth > 0 ? displayWidth : DEFAULT_DISPLAY_WIDTH;
        return ScreenGridAnnotator.normToPixelX(normX, w);
    }

    public static int normToPixelY(int normY, int displayHeight) {
        int h = displayHeight > 0 ? displayHeight : DEFAULT_DISPLAY_HEIGHT;
        return ScreenGridAnnotator.normToPixelY(normY, h);
    }

    // =========================================================================
    // 3. Bidirectional Action Translation (Pure DTO Mapping)
    // =========================================================================

    /**
     * Translates an Anthropic {@code computer_20250124}/{@code computer_20241022} tool input
     * into mkPro's canonical normalized {@code [0..1000]} action JSON.
     */
    public static ObjectNode translateAnthropicToCanonical(JsonNode input, int displayWidth, int displayHeight) {
        ObjectNode out = MAPPER.createObjectNode();
        if (input == null || !input.isObject()) {
            out.put("action", "screenshot");
            return out;
        }
        String act = input.path("action").asText("screenshot").trim().toLowerCase(Locale.ROOT);
        int[] coord = readCoordinatePair(input.get("coordinate"));
        int[] startCoord = readCoordinatePair(input.get("start_coordinate"));

        switch (act) {
            case "screenshot" -> out.put("action", "screenshot");
            case "left_click" -> {
                out.put("action", "click");
                out.put("button", "left");
                out.put("click_count", 1);
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "double_click" -> {
                out.put("action", "click");
                out.put("button", "left");
                out.put("click_count", 2);
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "triple_click" -> {
                out.put("action", "click");
                out.put("button", "left");
                out.put("click_count", 3);
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "right_click" -> {
                out.put("action", "click");
                out.put("button", "right");
                out.put("click_count", 1);
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "middle_click" -> {
                out.put("action", "click");
                out.put("button", "middle");
                out.put("click_count", 1);
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "mouse_move" -> {
                out.put("action", "move");
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "left_mouse_down" -> {
                out.put("action", "mouse_down");
                out.put("button", "left");
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "left_mouse_up" -> {
                out.put("action", "mouse_up");
                out.put("button", "left");
                putNormCoords(out, coord, displayWidth, displayHeight);
            }
            case "left_click_drag" -> {
                out.put("action", "drag");
                out.put("button", "left");
                if (startCoord != null) {
                    out.put("from_x", pixelToNormX(startCoord[0], displayWidth));
                    out.put("from_y", pixelToNormY(startCoord[1], displayHeight));
                }
                if (coord != null) {
                    out.put("to_x", pixelToNormX(coord[0], displayWidth));
                    out.put("to_y", pixelToNormY(coord[1], displayHeight));
                }
            }
            case "type" -> {
                out.put("action", "type");
                out.put("text", input.path("text").asText(""));
                out.put("press_enter", false);
            }
            case "key" -> {
                out.put("action", "key");
                out.put("key", input.path("text").asText(input.path("key").asText("Return")));
            }
            case "scroll" -> {
                out.put("action", "scroll");
                putNormCoords(out, coord, displayWidth, displayHeight);
                String dir = input.path("scroll_direction").asText("down").trim().toLowerCase(Locale.ROOT);
                int amount = Math.max(1, input.path("scroll_amount").asInt(3));
                out.put("direction", dir);
                out.put("clicks", amount);
                int dx = "left".equals(dir) ? -amount : ("right".equals(dir) ? amount : 0);
                int dy = "up".equals(dir) ? -amount : ("down".equals(dir) ? amount : 0);
                out.put("dx", dx);
                out.put("dy", dy);
            }
            case "wait" -> {
                out.put("action", "wait");
                double sec = input.path("duration").asDouble(1.0);
                out.put("mode", "sleep");
                out.put("timeout_ms", Math.max(100L, Math.round(sec * 1000.0)));
            }
            case "cursor_position" -> out.put("action", "cursor_position");
            default -> out.put("action", act);
        }
        return out;
    }

    /**
     * Translates a canonical mkPro action JSON back into Anthropic {@code computer_20250124} wire format.
     */
    public static ObjectNode translateCanonicalToAnthropic(JsonNode canonical, int displayWidth, int displayHeight) {
        ObjectNode out = MAPPER.createObjectNode();
        if (canonical == null || !canonical.isObject()) {
            out.put("action", "screenshot");
            return out;
        }
        String act = canonical.path("action").asText("screenshot").trim().toLowerCase(Locale.ROOT);
        switch (act) {
            case "screenshot" -> out.put("action", "screenshot");
            case "click" -> {
                String btn = canonical.path("button").asText("left").toLowerCase(Locale.ROOT);
                int count = canonical.path("click_count").asInt(1);
                String mapped = switch (btn) {
                    case "right" -> "right_click";
                    case "middle" -> "middle_click";
                    default -> count >= 3 ? "triple_click" : (count == 2 ? "double_click" : "left_click");
                };
                out.put("action", mapped);
                putPixelCoordinateArray(out, "coordinate", canonical.path("x").asInt(500), canonical.path("y").asInt(500), displayWidth, displayHeight);
            }
            case "move", "hover" -> {
                out.put("action", "mouse_move");
                putPixelCoordinateArray(out, "coordinate", canonical.path("x").asInt(canonical.path("to_x").asInt(500)),
                        canonical.path("y").asInt(canonical.path("to_y").asInt(500)), displayWidth, displayHeight);
            }
            case "drag" -> {
                out.put("action", "left_click_drag");
                putPixelCoordinateArray(out, "start_coordinate", canonical.path("from_x").asInt(0), canonical.path("from_y").asInt(0), displayWidth, displayHeight);
                putPixelCoordinateArray(out, "coordinate", canonical.path("to_x").asInt(500), canonical.path("to_y").asInt(500), displayWidth, displayHeight);
            }
            case "type" -> {
                out.put("action", "type");
                out.put("text", canonical.path("text").asText(""));
            }
            case "key" -> {
                out.put("action", "key");
                out.put("text", canonical.path("key").asText("Return"));
            }
            case "scroll" -> {
                out.put("action", "scroll");
                putPixelCoordinateArray(out, "coordinate", canonical.path("x").asInt(500), canonical.path("y").asInt(500), displayWidth, displayHeight);
                int dx = canonical.path("dx").asInt(0);
                int dy = canonical.path("dy").asInt(0);
                String dir = canonical.has("direction") ? canonical.path("direction").asText("down")
                        : (Math.abs(dx) > Math.abs(dy) ? (dx < 0 ? "left" : "right") : (dy < 0 ? "up" : "down"));
                int amount = canonical.has("clicks") ? canonical.path("clicks").asInt(3)
                        : Math.max(1, Math.max(Math.abs(dx), Math.abs(dy)));
                out.put("scroll_direction", dir);
                out.put("scroll_amount", amount);
            }
            case "wait" -> {
                out.put("action", "wait");
                long ms = canonical.path("timeout_ms").asLong(1000L);
                out.put("duration", ms / 1000.0);
            }
            case "cursor_position" -> out.put("action", "cursor_position");
            default -> out.put("action", act);
        }
        return out;
    }

    /**
     * Translates an OpenAI Responses {@code computer_use_preview} action object into mkPro's
     * canonical normalized {@code [0..1000]} action JSON.
     */
    public static ObjectNode translateOpenAiToCanonical(JsonNode actionNode, int displayWidth, int displayHeight) {
        ObjectNode out = MAPPER.createObjectNode();
        if (actionNode == null || !actionNode.isObject()) {
            out.put("action", "screenshot");
            return out;
        }
        String type = actionNode.path("type").asText("screenshot").trim().toLowerCase(Locale.ROOT);
        int px = actionNode.path("x").asInt(displayWidth / 2);
        int py = actionNode.path("y").asInt(displayHeight / 2);

        switch (type) {
            case "screenshot" -> out.put("action", "screenshot");
            case "click" -> {
                out.put("action", "click");
                out.put("button", mapOpenAiButton(actionNode.path("button").asText("left")));
                out.put("click_count", 1);
                out.put("x", pixelToNormX(px, displayWidth));
                out.put("y", pixelToNormY(py, displayHeight));
            }
            case "double_click" -> {
                out.put("action", "click");
                out.put("button", "left");
                out.put("click_count", 2);
                out.put("x", pixelToNormX(px, displayWidth));
                out.put("y", pixelToNormY(py, displayHeight));
            }
            case "move" -> {
                out.put("action", "move");
                out.put("x", pixelToNormX(px, displayWidth));
                out.put("y", pixelToNormY(py, displayHeight));
            }
            case "drag" -> {
                out.put("action", "drag");
                out.put("button", "left");
                JsonNode path = actionNode.get("path");
                if (path != null && path.isArray() && !path.isEmpty()) {
                    JsonNode first = path.get(0);
                    JsonNode last = path.get(path.size() - 1);
                    out.put("from_x", pixelToNormX(first.path("x").asInt(0), displayWidth));
                    out.put("from_y", pixelToNormY(first.path("y").asInt(0), displayHeight));
                    out.put("to_x", pixelToNormX(last.path("x").asInt(px), displayWidth));
                    out.put("to_y", pixelToNormY(last.path("y").asInt(py), displayHeight));
                } else {
                    out.put("from_x", pixelToNormX(actionNode.path("from_x").asInt(0), displayWidth));
                    out.put("from_y", pixelToNormY(actionNode.path("from_y").asInt(0), displayHeight));
                    out.put("to_x", pixelToNormX(px, displayWidth));
                    out.put("to_y", pixelToNormY(py, displayHeight));
                }
            }
            case "scroll" -> {
                out.put("action", "scroll");
                out.put("x", pixelToNormX(px, displayWidth));
                out.put("y", pixelToNormY(py, displayHeight));
                int sx = actionNode.path("scroll_x").asInt(0);
                int sy = actionNode.path("scroll_y").asInt(0);
                out.put("dx", scrollPixelsToClicks(sx));
                out.put("dy", scrollPixelsToClicks(sy));
            }
            case "type" -> {
                out.put("action", "type");
                out.put("text", actionNode.path("text").asText(""));
                out.put("press_enter", false);
            }
            case "keypress" -> {
                out.put("action", "key");
                List<String> keys = new ArrayList<>();
                JsonNode keysNode = actionNode.get("keys");
                if (keysNode != null && keysNode.isArray()) {
                    for (JsonNode k : keysNode) {
                        if (k != null && !k.asText("").isBlank()) {
                            keys.add(normalizeOpenAiKeyName(k.asText().trim()));
                        }
                    }
                }
                out.put("key", keys.isEmpty() ? "Return" : String.join("+", keys));
            }
            case "wait" -> {
                out.put("action", "wait");
                out.put("mode", "sleep");
                out.put("timeout_ms", Math.max(100L, actionNode.path("duration_ms").asLong(1000L)));
            }
            default -> out.put("action", type);
        }
        return out;
    }

    /**
     * Translates a canonical mkPro action JSON into an OpenAI {@code computer_call.action} object.
     */
    public static ObjectNode translateCanonicalToOpenAi(JsonNode canonical, int displayWidth, int displayHeight) {
        ObjectNode out = MAPPER.createObjectNode();
        if (canonical == null || !canonical.isObject()) {
            out.put("type", "screenshot");
            return out;
        }
        String act = canonical.path("action").asText("screenshot").trim().toLowerCase(Locale.ROOT);
        switch (act) {
            case "screenshot" -> out.put("type", "screenshot");
            case "click" -> {
                int count = canonical.path("click_count").asInt(1);
                if (count >= 2) {
                    out.put("type", "double_click");
                } else {
                    out.put("type", "click");
                    String btn = canonical.path("button").asText("left").toLowerCase(Locale.ROOT);
                    out.put("button", "middle".equals(btn) ? "wheel" : btn);
                }
                out.put("x", normToPixelX(canonical.path("x").asInt(500), displayWidth));
                out.put("y", normToPixelY(canonical.path("y").asInt(500), displayHeight));
            }
            case "move", "hover" -> {
                out.put("type", "move");
                out.put("x", normToPixelX(canonical.path("x").asInt(canonical.path("to_x").asInt(500)), displayWidth));
                out.put("y", normToPixelY(canonical.path("y").asInt(canonical.path("to_y").asInt(500)), displayHeight));
            }
            case "drag" -> {
                out.put("type", "drag");
                ArrayNode path = out.putArray("path");
                ObjectNode p0 = path.addObject();
                p0.put("x", normToPixelX(canonical.path("from_x").asInt(0), displayWidth));
                p0.put("y", normToPixelY(canonical.path("from_y").asInt(0), displayHeight));
                ObjectNode p1 = path.addObject();
                p1.put("x", normToPixelX(canonical.path("to_x").asInt(500), displayWidth));
                p1.put("y", normToPixelY(canonical.path("to_y").asInt(500), displayHeight));
            }
            case "scroll" -> {
                out.put("type", "scroll");
                out.put("x", normToPixelX(canonical.path("x").asInt(500), displayWidth));
                out.put("y", normToPixelY(canonical.path("y").asInt(500), displayHeight));
                out.put("scroll_x", canonical.path("dx").asInt(0) * 100);
                out.put("scroll_y", canonical.path("dy").asInt(0) * 100);
            }
            case "type" -> {
                out.put("type", "type");
                out.put("text", canonical.path("text").asText(""));
            }
            case "key" -> {
                out.put("type", "keypress");
                ArrayNode keys = out.putArray("keys");
                String raw = canonical.path("key").asText("Return");
                for (String k : raw.split("\\+")) {
                    if (!k.trim().isEmpty()) keys.add(k.trim());
                }
            }
            case "wait" -> {
                out.put("type", "wait");
                out.put("duration_ms", canonical.path("timeout_ms").asLong(1000L));
            }
            default -> out.put("type", act);
        }
        return out;
    }

    /**
     * Parses a yielded {@code computer_use_preview} tool-call argument JSON string into the
     * {@code action} object expected inside an OpenAI Responses {@code computer_call} item.
     */
    public static ObjectNode buildOpenAiComputerCallAction(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            ObjectNode fallback = MAPPER.createObjectNode();
            fallback.put("type", "screenshot");
            return fallback;
        }
        try {
            JsonNode parsed = MAPPER.readTree(argumentsJson);
            if (parsed != null && parsed.isObject()) {
                if (parsed.has("action") && parsed.get("action").isObject()) {
                    return (ObjectNode) parsed.get("action").deepCopy();
                }
                ObjectNode obj = (ObjectNode) parsed.deepCopy();
                if (!obj.has("type")) {
                    obj.put("type", "screenshot");
                }
                return obj;
            }
        } catch (Exception ignored) {}
        ObjectNode fallback = MAPPER.createObjectNode();
        fallback.put("type", "screenshot");
        return fallback;
    }

    // =========================================================================
    // 4. Sandbox Execution (Enforcing ComputerSafetyPolicy & KillSwitch)
    // =========================================================================

    /**
     * Executes an Anthropic {@code computer_20250124}/{@code computer_20241022} action on
     * {@link VmDesktopSandbox}, strictly enforcing {@link ComputerSafetyPolicy} and
     * {@link com.mkpro.infra.computer.ComputerUseKillSwitch}.
     */
    public static Map<String, Object> executeAnthropicAction(
            JsonNode input,
            int displayWidth,
            int displayHeight,
            String alias,
            VmDesktopSandbox sandbox
    ) {
        ObjectNode canonical = translateAnthropicToCanonical(input, displayWidth, displayHeight);
        return executeCanonicalOnSandbox(canonical, displayWidth, displayHeight, alias, sandbox);
    }

    /**
     * Executes an OpenAI {@code computer_use_preview} action on {@link VmDesktopSandbox},
     * strictly enforcing {@link ComputerSafetyPolicy} and
     * {@link com.mkpro.infra.computer.ComputerUseKillSwitch}.
     */
    public static Map<String, Object> executeOpenAiAction(
            JsonNode actionNode,
            int displayWidth,
            int displayHeight,
            String alias,
            VmDesktopSandbox sandbox
    ) {
        ObjectNode canonical = translateOpenAiToCanonical(actionNode, displayWidth, displayHeight);
        return executeCanonicalOnSandbox(canonical, displayWidth, displayHeight, alias, sandbox);
    }

    private static Map<String, Object> executeCanonicalOnSandbox(
            ObjectNode canonical,
            int displayWidth,
            int displayHeight,
            String alias,
            VmDesktopSandbox sandbox
    ) {
        if (sandbox == null) {
            return errorMap("VmDesktopSandbox is null.");
        }
        String effAlias = (alias != null && !alias.isBlank()) ? alias.trim() : "default";
        String act = canonical.path("action").asText("screenshot").toLowerCase(Locale.ROOT);
        boolean readOnly = "screenshot".equals(act) || "cursor_position".equals(act);

        // Enforce per-turn API approval policy
        Optional<String> turnPolicyErr = ComputerSafetyPolicy.checkTurnApprovalPolicy(!readOnly, "protocol:" + act);
        if (turnPolicyErr.isPresent()) {
            return errorMap(turnPolicyErr.get());
        }

        // Enforce kill-switch on mutating actions
        if (!readOnly) {
            try {
                sandbox.getKillSwitch().assertReady();
            } catch (IllegalStateException ex) {
                return errorMap(ex.getMessage());
            }
        }

        return switch (act) {
            case "screenshot" -> sandbox.captureScreenshot(effAlias, null, null, "protocol:screenshot", true);
            case "cursor_position" -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", "ok");
                out.put("x", normToPixelX(500, displayWidth));
                out.put("y", normToPixelY(500, displayHeight));
                yield out;
            }
            case "click" -> sandbox.click(
                    effAlias,
                    canonical.path("x").asInt(500),
                    canonical.path("y").asInt(500),
                    null,
                    canonical.path("button").asText("left"),
                    canonical.path("click_count").asInt(1),
                    List.of()
            );
            case "move", "mouse_down", "mouse_up" -> sandbox.moveOrDrag(
                    effAlias,
                    act,
                    canonical.path("x").asInt(500),
                    canonical.path("y").asInt(500),
                    canonical.path("x").asInt(500),
                    canonical.path("y").asInt(500),
                    canonical.path("button").asText("left"),
                    1
            );
            case "drag" -> sandbox.moveOrDrag(
                    effAlias,
                    "drag",
                    canonical.path("from_x").asInt(0),
                    canonical.path("from_y").asInt(0),
                    canonical.path("to_x").asInt(500),
                    canonical.path("to_y").asInt(500),
                    canonical.path("button").asText("left"),
                    10
            );
            case "type" -> sandbox.type(
                    effAlias,
                    canonical.path("text").asText(""),
                    canonical.path("press_enter").asBoolean(false),
                    false
            );
            case "key" -> {
                String combo = canonical.path("key").asText("Return");
                Optional<String> keyErr = ComputerSafetyPolicy.validateKeyCombo(combo);
                if (keyErr.isPresent()) {
                    yield errorMap(keyErr.get());
                }
                yield sandbox.key(effAlias, combo);
            }
            case "scroll" -> sandbox.scroll(
                    effAlias,
                    canonical.path("x").asInt(500),
                    canonical.path("y").asInt(500),
                    canonical.path("dx").asInt(0),
                    canonical.path("dy").asInt(0)
            );
            case "wait" -> sandbox.waitForScreen(
                    effAlias,
                    canonical.path("mode").asText("sleep"),
                    canonical.path("timeout_ms").asLong(1000L),
                    0.5
            );
            default -> errorMap("Unsupported computer protocol action: '" + act + "'.");
        };
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static int[] readCoordinatePair(JsonNode node) {
        if (node != null && node.isArray() && node.size() >= 2) {
            return new int[]{node.get(0).asInt(0), node.get(1).asInt(0)};
        }
        return null;
    }

    private static void putNormCoords(ObjectNode out, int[] coord, int displayWidth, int displayHeight) {
        if (coord != null) {
            out.put("x", pixelToNormX(coord[0], displayWidth));
            out.put("y", pixelToNormY(coord[1], displayHeight));
        } else {
            out.put("x", 500);
            out.put("y", 500);
        }
    }

    private static void putPixelCoordinateArray(ObjectNode out, String field, int normX, int normY, int displayWidth, int displayHeight) {
        ArrayNode arr = out.putArray(field);
        arr.add(normToPixelX(normX, displayWidth));
        arr.add(normToPixelY(normY, displayHeight));
    }

    private static String mapOpenAiButton(String raw) {
        if (raw == null || raw.isBlank()) return "left";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "right" -> "right";
            case "wheel", "middle", "center" -> "middle";
            default -> "left";
        };
    }

    private static int scrollPixelsToClicks(int px) {
        if (px == 0) return 0;
        int clicks = (int) Math.round(px / 100.0);
        if (clicks == 0) {
            clicks = px > 0 ? 1 : -1;
        }
        return Math.max(-25, Math.min(25, clicks));
    }

    private static String normalizeOpenAiKeyName(String key) {
        return switch (key.toLowerCase(Locale.ROOT)) {
            case "enter", "return" -> "Return";
            case "esc", "escape" -> "Escape";
            case "backspace" -> "BackSpace";
            case "tab" -> "Tab";
            case "space" -> "space";
            case "ctrl", "control" -> "ctrl";
            case "alt" -> "alt";
            case "shift" -> "shift";
            case "cmd", "meta", "super", "win", "windows" -> "super";
            case "del", "delete" -> "Delete";
            default -> key;
        };
    }

    private static Map<String, Object> errorMap(String msg) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("status", "error");
        err.put("error", msg != null ? msg : "Unknown error");
        return err;
    }
}
