package com.seongnam.converter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 성남시 수집 데이터 → Elasticsearch 색인 필드 형식 변환기
 * 
 * seongnam.json 색인 필드:
 * id, hostName, hostUrl, url, subject, body, embedField, writer, dept, contact, regdate, baseUrl, 1depth, 2depth, 3depth, file
 * 
 * 필드 변환 규칙:
 * 1. DOCID → id
 * 2. title → subject
 * 3. content → body (telno 있으면 전화번호 추가)
 * 4. content_mkdown → embedField
 * 5. mdfr_dt → regdate
 * 6. menu_url → url (hostUrl + menu_url)
 * 7. menu_nm_path → hostName, 1depth, 2depth, 3depth
 * 8. HTML 엔티티(&middot 등) → 실제 기호로 변환
 */
public class DataFormatter {

    private static final String HOST_URL = "https://www.seongnam.go.kr";
    
    // HTML 엔티티 → 실제 문자 매핑
    private static final Map<String, String> HTML_ENTITIES = new HashMap<>();
    
    static {
        // HTML 엔티티 매핑
        HTML_ENTITIES.put("&middot;", "·");
        HTML_ENTITIES.put("&middot", "·");
        HTML_ENTITIES.put("&bull;", "•");
        HTML_ENTITIES.put("&ndash;", "–");
        HTML_ENTITIES.put("&mdash;", "—");
        HTML_ENTITIES.put("&lsquo;", "\u2018");
        HTML_ENTITIES.put("&rsquo;", "\u2019");
        HTML_ENTITIES.put("&ldquo;", "\u201C");
        HTML_ENTITIES.put("&rdquo;", "\u201D");
        HTML_ENTITIES.put("&nbsp;", " ");
        HTML_ENTITIES.put("&amp;", "&");
        HTML_ENTITIES.put("&lt;", "<");
        HTML_ENTITIES.put("&gt;", ">");
        HTML_ENTITIES.put("&quot;", "\"");
        HTML_ENTITIES.put("&apos;", "'");
        HTML_ENTITIES.put("&rarr;", "→");
        HTML_ENTITIES.put("&larr;", "←");
        HTML_ENTITIES.put("&uarr;", "↑");
        HTML_ENTITIES.put("&darr;", "↓");
        HTML_ENTITIES.put("&harr;", "↔");
        HTML_ENTITIES.put("&copy;", "©");
        HTML_ENTITIES.put("&reg;", "®");
        HTML_ENTITIES.put("&trade;", "™");
        HTML_ENTITIES.put("&sdot;", "⋅");
        // 숫자형 엔티티 (원문자 등)
        HTML_ENTITIES.put("&#9312;", "①");
        HTML_ENTITIES.put("&#9313;", "②");
        HTML_ENTITIES.put("&#9314;", "③");
        HTML_ENTITIES.put("&#9315;", "④");
        HTML_ENTITIES.put("&#9316;", "⑤");
        HTML_ENTITIES.put("&#9317;", "⑥");
        HTML_ENTITIES.put("&#9318;", "⑦");
        HTML_ENTITIES.put("&#9319;", "⑧");
        HTML_ENTITIES.put("&#9320;", "⑨");
        HTML_ENTITIES.put("&#9321;", "⑩");
    }
    
    private final ObjectMapper objectMapper;
    
    public DataFormatter() {
        this.objectMapper = new ObjectMapper();
    }
    
    /**
     * 원본 JSON 노드를 Elasticsearch 색인 형식으로 변환
     * 
     * seongnam.json 색인 필드 출력:
     * id, hostName, hostUrl, url, subject, body, embedField, writer, dept, contact, regdate, baseUrl, 1depth, 2depth, 3depth, file
     * 
     * @param source 원본 JSON 노드
     * @return 변환된 JSON 노드
     */
    public ObjectNode format(JsonNode source) {
        return format(source, "");
    }

    public ObjectNode format(JsonNode source, String collectionAlias) {
        ObjectNode result = objectMapper.createObjectNode();
        
        // id 관련 필드만 있는지 확인 (삭제용)
        if (isDeleteMode(source)) {
            String idValue = extractIdValue(source);
            if (hasOpenSearchId(source)) {
                result.put("_id", idValue);
            } else {
                result.put("_id", buildDocumentId(collectionAlias, idValue));
            }
            return result;
        }
        
        // 색인용: 기존 변환 로직
        // 1. DOCID, ALIAS → id, _id (ALIAS + DOCID)
        String docId = getStringValue(source, "DOCID");
        String alias = getStringValue(source, "ALIAS");
        result.put("id", docId);
        result.put("_id", alias + "_" + docId);
        
        // 2. title → subject
        String title = replaceHtmlEntities(getStringValue(source, "title"));
        result.put("subject", title);
        
        // 3. content → body (telno 처리 포함)
        String content = replaceHtmlEntities(getStringValue(source, "content"));
        String telno = getStringValue(source, "telno");
        if (telno != null && !telno.isEmpty()) {
            content = content + "\n전화번호 : " + telno;
        }
        result.put("body", content);
        
        // 4. content_mkdown → embedField
        String contentMkdown = replaceHtmlEntities(getStringValue(source, "content_mkdown"));
        result.put("embedField", contentMkdown);
        
        // 5. mdfr_dt → regdate (날짜 형식 변환: yyyy-MM-dd HH:mm:ss → yyyyMMddHHmmss)
        String mdfrDt = getStringValue(source, "mdfr_dt");
        String regdate = convertDateFormat(mdfrDt);
        result.put("regdate", regdate);
        
        // 6. menu_url → url (hostUrl + menu_url)
        String menuUrl = getStringValue(source, "menu_url");
        String fullUrl = HOST_URL + menuUrl;
        result.put("url", fullUrl);
        result.put("hostUrl", HOST_URL);
        result.put("baseUrl", HOST_URL);
        
        // 7. menu_nm_path → hostName, 1depth, 2depth, 3depth
        String menuNmPath = replaceHtmlEntities(getStringValue(source, "menu_nm_path"));
        result.put("hostName", menuNmPath);
        
        // menu_nm_path를 '>' 로 분리하여 depth 필드 생성
        String[] depths = splitMenuPath(menuNmPath);
        result.put("1depth", depths[0]);
        result.put("2depth", depths[1]);
        result.put("3depth", depths[2]);
        
        // 8. writer (작성자) - 원본에 writer, creatr_nm 등이 있으면 사용
        String writer = getStringValue(source, "writer");
        if (writer.isEmpty()) {
            writer = getStringValue(source, "creatr_nm");
        }
        result.put("writer", writer);
        
        // 9. dept (부서) - 원본에 dept, dept_nm, insti_code_nm 등이 있으면 사용
        String dept = getStringValue(source, "dept");
        if (dept.isEmpty()) {
            dept = getStringValue(source, "dept_nm");
        }
        if (dept.isEmpty()) {
            dept = getStringValue(source, "insti_code_nm");
        }
        result.put("dept", dept);
        
        // 10. contact (연락처) - telno 필드 사용
        String contact = getStringValue(source, "telno");
        if (contact.isEmpty()) {
            contact = getStringValue(source, "contact");
        }
        result.put("contact", contact);
        
        // 11. file (첨부파일) - 원본에 file, atch_file 등이 있으면 사용
        if (source.has("file") && !source.get("file").isNull()) {
            result.set("file", source.get("file"));
        } else if (source.has("atch_file") && !source.get("atch_file").isNull()) {
            result.set("file", source.get("atch_file"));
        } else {
            result.putArray("file"); // 빈 배열
        }
        
        // 12. ALIAS
        result.put("ALIAS", alias);
        
        return result;
    }
    
    /**
     * HTML 엔티티를 실제 문자로 변환
     */
    public String replaceHtmlEntities(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        
        String result = input;
        
        // 정의된 HTML 엔티티 변환
        for (Map.Entry<String, String> entry : HTML_ENTITIES.entrySet()) {
            result = result.replace(entry.getKey(), entry.getValue());
        }
        
        // 숫자형 HTML 엔티티 변환 (&#숫자;)
        Pattern numericPattern = Pattern.compile("&#(\\d+);?");
        Matcher matcher = numericPattern.matcher(result);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            int codePoint = Integer.parseInt(matcher.group(1));
            String replacement = String.valueOf((char) codePoint);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        result = sb.toString();
        
        // 16진수 HTML 엔티티 변환 (&#x숫자;)
        Pattern hexPattern = Pattern.compile("&#x([0-9a-fA-F]+);?");
        matcher = hexPattern.matcher(result);
        sb = new StringBuffer();
        while (matcher.find()) {
            int codePoint = Integer.parseInt(matcher.group(1), 16);
            String replacement = String.valueOf((char) codePoint);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        
        return sb.toString();
    }
    
    /**
     * menu_nm_path를 '>'로 분리하여 depth 배열 반환
     * 예: "성남시청>성남소식>새소식" → ["성남시청", "성남소식", "새소식"]
     */
    private String[] splitMenuPath(String menuNmPath) {
        String[] depths = new String[]{"", "", ""};
        
        if (menuNmPath == null || menuNmPath.isEmpty()) {
            return depths;
        }
        
        String[] parts = menuNmPath.split(">");
        for (int i = 0; i < parts.length && i < 3; i++) {
            depths[i] = parts[i].trim();
        }
        
        return depths;
    }
    
    /**
     * 날짜 형식 변환: yyyy-MM-dd HH:mm:ss → yyyyMMddHHmmss
     */
    private String convertDateFormat(String dateStr) {
        if (dateStr == null || dateStr.isEmpty()) {
            return "";
        }
        
        // 이미 yyyyMMddHHmmss 형식이면 그대로 반환
        if (dateStr.matches("\\d{14}")) {
            return dateStr;
        }
        
        // yyyy-MM-dd HH:mm:ss 형식에서 변환
        return dateStr.replaceAll("[\\-\\s:]", "");
    }
    
    /**
     * JSON 노드에서 문자열 값 추출
     */
    private String getStringValue(JsonNode node, String fieldName) {
        JsonNode fieldNode = node.get(fieldName);
        if (fieldNode == null || fieldNode.isNull()) {
            return "";
        }
        return fieldNode.asText();
    }
    
    /**
     * 삭제 모드인지 확인 (id 관련 필드만 있는 경우)
     * id 관련 필드: DOCID, docID, docid, id, ID, _id 등 (대소문자 무관)
     */
    private boolean isDeleteMode(JsonNode source) {
        int fieldCount = 0;
        var fields = source.fieldNames();
        while (fields.hasNext()) {
            String fieldName = fields.next();
            fieldCount++;
            // id 관련 필드가 아니면 삭제 모드 아님
            if (!isIdField(fieldName)) {
                return false;
            }
        }
        // 필드가 있고 모두 id 관련 필드면 삭제 모드
        return fieldCount > 0;
    }
    
    /**
     * id 관련 필드인지 확인 (대소문자 무관)
     */
    private boolean isIdField(String fieldName) {
        String lower = fieldName.toLowerCase();
        return lower.equals("id") || lower.equals("_id") || 
               lower.equals("docid") || lower.contains("id");
    }

    private boolean hasOpenSearchId(JsonNode source) {
        var fields = source.fieldNames();
        while (fields.hasNext()) {
            if ("_id".equalsIgnoreCase(fields.next())) {
                return true;
            }
        }
        return false;
    }
    
    /**
     * id 값 추출 (DOCID, docID, docid, id, ID, _id 등에서)
     */
    private String extractIdValue(JsonNode source) {
        // 우선순위: _id > DOCID > docid > id (대소문자 무관)
        String[] priorityFields = {"_id", "DOCID", "docID", "DocId", "docid", "ID", "Id", "id"};
        
        for (String field : priorityFields) {
            if (source.has(field) && !source.get(field).isNull()) {
                return source.get(field).asText();
            }
        }
        
        // 우선순위에 없으면 id를 포함하는 첫 번째 필드 값 반환
        var fields = source.fieldNames();
        while (fields.hasNext()) {
            String fieldName = fields.next();
            if (fieldName.toLowerCase().contains("id")) {
                return source.get(fieldName).asText();
            }
        }
        
        return "";
    }

    /**
     * OpenSearch _id 생성. 삭제 데이터처럼 ALIAS가 없는 경우 collection 폴더명을 prefix로 사용한다.
     */
    private String buildDocumentId(String alias, String docId) {
        if (docId == null || docId.isEmpty()) {
            return "";
        }

        if (alias == null || alias.isEmpty()) {
            return docId;
        }

        String prefix = alias + "_";
        if (docId.startsWith(prefix)) {
            return docId;
        }

        return prefix + docId;
    }
}
