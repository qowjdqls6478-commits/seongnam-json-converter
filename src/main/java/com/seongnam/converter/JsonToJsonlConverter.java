package com.seongnam.converter;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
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

    private final ObjectMapper objectMapper;
    private final DataFormatter dataFormatter;
    private int totalFiles = 0;
    private int totalRecords = 0;

    public JsonToJsonlConverter() {
        this.objectMapper = new ObjectMapper();
        this.objectMapper.disable(SerializationFeature.INDENT_OUTPUT);
        this.dataFormatter = new DataFormatter();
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

        String defaultCollectionAlias = resolveCollectionAlias(input);

        if (Files.isRegularFile(input)) {
            // 단일 파일 처리
            if (!input.toString().toLowerCase().endsWith(".json")) {
                throw new IllegalArgumentException("JSON 파일이 아닙니다: " + input);
            }
            Files.createDirectories(output);
            Path outputFile = output.resolve(input.getFileName().toString());
            processFile(input, outputFile, defaultCollectionAlias);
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
                    String collectionAlias = resolveCollectionAlias(input, relativePath);

                    Files.createDirectories(outputFile.getParent());
                    processFile(jsonFile, outputFile, collectionAlias);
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
     * - 읽기: malformed 바이트 → REPLACE (오류 무시)
     * - 쓰기: unmappable 문자 → REPLACE (오류 무시)
     */
    private void processFile(Path inputFile, Path outputFile, String collectionAlias) throws IOException {
        System.out.printf("처리 중: %s%n", inputFile);
        int recordCount = 0;

        // 읽기 시 깨진 바이트 대체 처리
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        // 쓰기 시 인코딩 불가 문자 대체 처리
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        JsonFactory factory = objectMapper.getFactory();

        try (JsonParser parser = factory.createParser(
                     new InputStreamReader(new FileInputStream(inputFile.toFile()), decoder));
             BufferedWriter writer = new BufferedWriter(
                     new OutputStreamWriter(new FileOutputStream(outputFile.toFile()), encoder))) {

            // 배열 시작 토큰 '[' 건너뛰기
            JsonToken token = parser.nextToken();
            if (token != JsonToken.START_ARRAY) {
                // 단일 객체인 경우
                if (token == JsonToken.START_OBJECT) {
                    ObjectNode node = objectMapper.readTree(parser);
                    ObjectNode normalized = normalizeRecord(node, collectionAlias);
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
                    ObjectNode normalized = normalizeRecord(node, collectionAlias);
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
     * 레코드를 정규화: DataFormatter를 사용하여 필드 변환 수행
     *
     * DataFormatter가 처리하는 변환:
     * 1. DOCID → id, _id
     * 2. content → body (telno 포함 시 전화번호 추가)
     * 3. content_mkdown → embedField
     * 4. mdfr_dt → regdate
     * 5. menu_url → url (hostUrl + menu_url)
     * 6. menu_nm_path → hostName, 1depth, 2depth, 3depth
     * 7. HTML 엔티티 → 실제 기호 변환
     */
    private ObjectNode normalizeRecord(ObjectNode original, String collectionAlias) {
        return dataFormatter.format(original, collectionAlias);
    }

    private String resolveCollectionAlias(Path input) {
        Path aliasPath = Files.isRegularFile(input) ? input.getParent() : input;
        if (aliasPath == null || aliasPath.getFileName() == null) {
            return "";
        }
        return aliasPath.getFileName().toString();
    }

    private String resolveCollectionAlias(Path inputRoot, Path relativePath) {
        if (relativePath != null && relativePath.getNameCount() > 1) {
            String firstPath = relativePath.getName(0).toString();
            if (isModeFolder(firstPath)) {
                if (relativePath.getNameCount() > 2) {
                    return relativePath.getName(1).toString();
                }
            } else {
                return firstPath;
            }
        }
        return resolveCollectionAlias(inputRoot);
    }

    private boolean isModeFolder(String folderName) {
        return "static".equalsIgnoreCase(folderName) || "dynamic".equalsIgnoreCase(folderName);
    }
}
