package com.xiangli.infrastructure.amap;

import com.xiangli.common.result.Result;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 高德 place/text 响应解析器。
 * <p>
 * 高德返回的 JSON 有两个坑：
 * <ul>
 *   <li>{@code biz_ext}、{@code business} 在无数据时可能是空数组 {@code []}，而不是对象；</li>
 *   <li>{@code opentime}、{@code rating} 等字段偶尔是数组。</li>
 * </ul>
 * 这里统一用 JsonNode 读取并折叠成字符串，避免为每种形状写 DTO。
 */
@Component
public class AmapPlaceParser {

    private final ObjectMapper objectMapper;

    public AmapPlaceParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * @param json 高德接口原始响应
     * @return 清洗后的 POI 列表，不会返回 null
     * @throws AmapApiException 响应不是合法 JSON，或高德返回 status != 1
     */
    public List<AmapPoi> parse(String json) {
        JsonNode root;
        try {
            root = objectMapper.readTree(json == null ? "" : json);
        } catch (Exception e) {
            throw new AmapApiException("高德接口响应解析失败：" + e.getMessage(), "", e);
        }
        if (root == null || root.isMissingNode()) {
            throw new AmapApiException("高德接口返回了空响应", "");
        }

        String status = text(root, "status");
        if (!"1".equals(status)) {
            String info = text(root, "info");
            String infocode = text(root, "infocode");
            String message = "高德接口返回错误：" + (info.isEmpty() ? "未知错误" : info)
                    + (infocode.isEmpty() ? "" : "（infocode=" + infocode + "）");
            throw new AmapApiException(message, infocode);
        }

        JsonNode pois = root.get("pois");
        if (pois == null || !pois.isArray() || pois.isEmpty()) {
            return Collections.emptyList();
        }

        List<AmapPoi> result = new ArrayList<>(pois.size());
        for (JsonNode node : pois) {
            AmapPoi poi = toPoi(node);
            if (poi != null) {
                result.add(poi);
            }
        }
        return result;
    }

    private AmapPoi toPoi(JsonNode node) {
        String name = text(node, "name");
        if (name.isEmpty()) {
            return null;
        }

        Double lng = null;
        Double lat = null;
        String[] location = text(node, "location").split(",");
        if (location.length >= 2) {
            lng = number(location[0]);
            lat = number(location[1]);
        }

        JsonNode biz = objectNode(node.get("biz_ext"));
        Double rating = biz == null ? null : number(text(biz, "rating"));
        Double cost = biz == null ? null : number(text(biz, "cost"));

        JsonNode business = objectNode(node.get("business"));
        String openTime = business == null ? "" : text(business, "opentime");

        List<String> photos = new ArrayList<>();
        JsonNode photosNode = node.get("photos");
        if (photosNode != null && photosNode.isArray()) {
            for (JsonNode photo : photosNode) {
                String url = text(photo, "url");
                if (!url.isEmpty()) {
                    photos.add(url);
                }
            }
        }

        return new AmapPoi(
                text(node, "id"),
                name,
                text(node, "type"),
                text(node, "address"),
                text(node, "adname"),
                lng,
                lat,
                rating,
                cost,
                openTime,
                List.copyOf(photos)
        );
    }

    /**
     * 高德的 biz_ext / business 正常是对象，无数据时是空数组，偶尔数组里塞一个对象。
     */
    private static JsonNode objectNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isArray()) {
            return node.isEmpty() ? null : objectNode(node.get(0));
        }
        return node.isObject() ? node : null;
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return "";
        }
        if (value.isArray()) {
            if (value.isEmpty()) {
                return "";
            }
            JsonNode first = value.get(0);
            return first.isValueNode() ? first.asText("").trim() : "";
        }
        return value.asText("").trim();
    }

    private static Double number(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
