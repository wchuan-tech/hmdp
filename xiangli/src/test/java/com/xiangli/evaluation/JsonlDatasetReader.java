package com.xiangli.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 读取 JSONL 格式的 Golden Dataset，并做字段校验。
 */
public class JsonlDatasetReader {

    private final ObjectMapper objectMapper = new ObjectMapper();

    public List<EvalCase> read(String location) {
        if (location == null || location.isBlank()) {
            throw new IllegalArgumentException("数据集路径为空");
        }
        List<EvalCase> cases = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        try (BufferedReader reader = open(location)) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                EvalCase evalCase = parseLine(line, lineNo);
                if (!ids.add(evalCase.id())) {
                    throw new IllegalArgumentException("数据集 " + location + " 第 " + lineNo + " 行：id 重复 " + evalCase.id());
                }
                cases.add(evalCase);
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取数据集失败: " + location + " -> " + e.getMessage(), e);
        }
        if (cases.isEmpty()) {
            throw new IllegalArgumentException("数据集为空: " + location);
        }
        return cases;
    }

    private EvalCase parseLine(String line, int lineNo) {
        try {
            JsonNode node = objectMapper.readTree(line);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("不是 JSON 对象: " + line);
            }
            String id = requiredText(node, "id");
            String query = requiredText(node, "query");
            String referenceAnswer = requiredText(node, "reference_answer");
            JsonNode expected = node.get("expected_doc_ids");
            if (expected == null || !expected.isArray() || expected.isEmpty()) {
                throw new IllegalArgumentException("expected_doc_ids 必须是非空数组");
            }
            List<String> expectedIds = new ArrayList<>();
            for (JsonNode item : expected) {
                String docId = item.asText("").trim();
                if (docId.isEmpty()) {
                    throw new IllegalArgumentException("expected_doc_ids 含空值");
                }
                expectedIds.add(docId);
            }
            return new EvalCase(id, query, expectedIds, referenceAnswer);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("数据集第 " + lineNo + " 行无效：" + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalArgumentException("数据集第 " + lineNo + " 行不是合法 JSON：" + e.getMessage(), e);
        }
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().trim().isEmpty()) {
            throw new IllegalArgumentException("字段 " + field + " 缺失或为空");
        }
        return value.asText().trim();
    }

    private BufferedReader open(String location) throws IOException {
        if (location.startsWith("classpath:")) {
            String path = location.substring("classpath:".length());
            ClassPathResource resource = new ClassPathResource(path);
            if (!resource.exists()) {
                throw new IOException("classpath 资源不存在: " + path);
            }
            InputStream in = resource.getInputStream();
            return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        Path path = Paths.get(location);
        if (!Files.isRegularFile(path)) {
            throw new IOException("文件不存在: " + location);
        }
        return Files.newBufferedReader(path, StandardCharsets.UTF_8);
    }
}
