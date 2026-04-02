package com.seongnam.converter;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * JSON → JSONL 변환기
 *
 * 성남시 수집 데이터(각 카테고리별 JSON)를 Elasticsearch 색인용 JSONL로 변환.
 * 공통 필수 필드: _id, title, content, content_mkdown, date, menu_nm_path, menu_url, ALIAS
 * _id는 DOCID 값을 기반으로 별도 생성 (Elasticsearch 색인용)
 *
 * 사용법: java -jar json-to-jsonl.jar <inputPath> <outputPath>
 *   - inputPath : JSON 파일 또는 JSON 파일들이 있는 디렉토리 (하위 폴더 포함)
 *   - outputPath: JSONL 출력 디렉토리 (입력 구조 유지)
 */
public class JsonToJsonlConverter {

    // 필수 필드 목록 (_id는 DOCID 기반으로 별도 생성)
    private static final List<String> REQUIRED_FIELDS = List.of(
            "_id", "title", "content", "content_mkdown", "date", "menu_nm_path", "menu_url", "ALIAS"
    );

    // 원본 필드 → 필수 필드 매핑 (원본의 필드명이 다를 경우 변환)
    private static final Map<String, String> FIELD_MAPPING = Map.of(
            "DATE", "date"
    );

    private final ObjectMapper objectMapper;
    private int totalFiles = 0;
    private int totalRecords = 0;

    public JsonToJsonlConverter() {
        this.objectMapper = new ObjectMapper();
        this.objectMapper.disable(SerializationFeature.INDENT_OUTPUT);
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("사용법: java -jar json-to-jsonl.jar <inputPath> <outputPath>");
            System.out.println("  inputPath  : JSON 파일 경로 또는 디렉토리 경로");
            System.out.println("  outputPath : JSONL 출력 디렉토리 경로");
            System.exit(1);
        }

        String inputPath = args[0];
        String outputPath = args[1];

        JsonToJsonlConverter converter = new JsonToJsonlConverter();
        try {
            converter.convert(inputPath, outputPath);
        } catch (Exception e) {
            System.err.println("변환 중 오류 발생: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    public void convert(String inputPath, String outputPath) throws IOException {
        Path input = Paths.get(inputPath).toAbsolutePath().normalize();
        Path output = Paths.get(outputPath).toAbsolutePath().normalize();

        if (!Files.exists(input)) {
            throw new FileNotFoundException("입력 경로를 찾을 수 없습니다: " + input);
        }

        if (Files.isRegularFile(input)) {
            // 단일 파일 처리
            if (!input.toString().toLowerCase().endsWith(".json")) {
                throw new IllegalArgumentException("JSON 파일이 아닙니다: " + input);
            }
            Files.createDirectories(output);
            Path outputFile = output.resolve(input.getFileName().toString());
            processFile(input, outputFile);
        } else if (Files.isDirectory(input)) {
            // 디렉토리 처리 - 하위 폴더 구조 유지
            try (Stream<Path> paths = Files.walk(input)) {
                List<Path> jsonFiles = paths
                        .filter(Files::isRegularFile)
                        .filter(p -> p.toString().toLowerCase().endsWith(".json"))
                        .sorted()
                        .toList();

                if (jsonFiles.isEmpty()) {
                    System.out.println("JSON 파일을 찾을 수 없습니다: " + input);
                    return;
                }

                for (Path jsonFile : jsonFiles) {
                    // 입력 기준 상대 경로 계산 → 출력에도 동일 구조 유지
                    Path relativePath = input.relativize(jsonFile);
                    Path outputFile = output.resolve(relativePath);

                    Files.createDirectories(outputFile.getParent());
                    processFile(jsonFile, outputFile);
                }
            }
        } else {
            throw new IllegalArgumentException("유효하지 않은 경로입니다: " + input);
        }

        System.out.println("========================================");
        System.out.println("변환 완료!");
        System.out.printf("처리 파일 수: %d%n", totalFiles);
        System.out.printf("총 레코드 수: %d%n", totalRecords);
        System.out.println("출력 경로: " + output);
    }

    /**
     * 단일 JSON 파일을 JSONL로 변환
     * JSON 배열을 스트리밍 방식으로 읽어 메모리 효율적으로 처리
     */
    private void processFile(Path inputFile, Path outputFile) throws IOException {
        System.out.printf("처리 중: %s%n", inputFile);
        int recordCount = 0;

        JsonFactory factory = objectMapper.getFactory();

        try (JsonParser parser = factory.createParser(
                     new InputStreamReader(new FileInputStream(inputFile.toFile()), StandardCharsets.UTF_8));
             BufferedWriter writer = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {

            // 배열 시작 토큰 '[' 건너뛰기
            JsonToken token = parser.nextToken();
            if (token != JsonToken.START_ARRAY) {
                // 단일 객체인 경우
                if (token == JsonToken.START_OBJECT) {
                    ObjectNode node = objectMapper.readTree(parser);
                    ObjectNode normalized = normalizeRecord(node);
                    writer.write(objectMapper.writeValueAsString(normalized));
                    writer.newLine();
                    recordCount++;
                } else {
                    System.err.printf("  경고: JSON 배열 형식이 아닙니다 - %s%n", inputFile);
                    return;
                }
            } else {
                // 배열 내 각 객체를 순차적으로 읽기
                while (parser.nextToken() == JsonToken.START_OBJECT) {
                    ObjectNode node = objectMapper.readTree(parser);
                    ObjectNode normalized = normalizeRecord(node);
                    writer.write(objectMapper.writeValueAsString(normalized));
                    writer.newLine();
                    recordCount++;
                }
            }
        }

        totalFiles++;
        totalRecords += recordCount;
        System.out.printf("  → %s (%d건)%n", outputFile.getFileName(), recordCount);
    }

    /**
     * 레코드를 정규화: _id 생성 + 필드 매핑 적용 + 필수 필드 보장
     *
     * 1. DOCID 값으로 _id 필드를 별도 생성 (Elasticsearch 색인용)
     * 2. 원본 필드 중 매핑 대상(DATE→date)은 변환하여 추가
     * 3. 나머지 원본 필드는 그대로 유지 (DOCID 포함)
     * 4. 필수 필드가 없으면 빈 문자열로 추가
     */
    private ObjectNode normalizeRecord(ObjectNode original) {
        ObjectNode result = objectMapper.createObjectNode();

        // _id 필드 생성: DOCID 값을 기반으로
        if (original.has("DOCID")) {
            result.put("_id", original.get("DOCID").asText());
        }

        // 매핑 대상 원본 필드명 집합 (이 필드들은 원본 키로는 출력하지 않음)
        Set<String> mappedSourceFields = FIELD_MAPPING.keySet();

        // 1단계: 매핑된 필드 먼저 추가 (date를 앞쪽에 배치)
        for (Map.Entry<String, String> entry : FIELD_MAPPING.entrySet()) {
            String sourceField = entry.getKey();
            String targetField = entry.getValue();
            if (original.has(sourceField)) {
                result.set(targetField, original.get(sourceField));
            }
        }

        // 2단계: 원본의 나머지 필드를 그대로 복사 (매핑 원본 필드는 제외)
        Iterator<String> fieldNames = original.fieldNames();
        while (fieldNames.hasNext()) {
            String fieldName = fieldNames.next();
            if (!mappedSourceFields.contains(fieldName)) {
                result.set(fieldName, original.get(fieldName));
            }
        }

        // 3단계: 필수 필드가 누락된 경우 빈 문자열로 추가
        for (String requiredField : REQUIRED_FIELDS) {
            if (!result.has(requiredField)) {
                result.put(requiredField, "");
            }
        }

        return result;
    }
}
