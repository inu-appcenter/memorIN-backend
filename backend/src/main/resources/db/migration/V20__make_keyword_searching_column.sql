-- content는 [{"text":"...", ...}, ...] 형태의 JSON 배열이라, content::text로 검색하면
-- "text" 같은 키 이름과 중괄호·따옴표 같은 JSON 문법까지 검색 대상이 되어버린다(#??? 리포트).
-- 실제 본문 텍스트만 뽑아내는 IMMUTABLE 함수를 만들고, 이를 GENERATED 컬럼으로 저장해
-- 검색·정확도 계산·인덱스가 전부 이 컬럼 하나를 기준으로 동작하게 한다.
CREATE FUNCTION post_content_text(content jsonb) RETURNS text AS $$
SELECT string_agg(value, ' ')
FROM jsonb_array_elements_text(
         jsonb_path_query_array(content, '$[*].text')
     ) AS t(value)
    $$ LANGUAGE sql IMMUTABLE;

ALTER TABLE posts
    ADD COLUMN content_text text GENERATED ALWAYS AS (post_content_text(content)) STORED;

-- 기존 raw JSON 기준 trigram 인덱스를 제거하고 추출된 텍스트 컬럼 기준으로 다시 만든다.
DROP INDEX IF EXISTS idx_posts_content_trgm;
CREATE INDEX idx_posts_content_text_trgm ON posts USING GIN (LOWER(content_text) gin_trgm_ops);

-- 주의 사항 : 'GENERATED ... STORED' 컬럼을 기존 테이블에 추가하면 Postgres가 테이블 전체를 다시 쓴다(ACCESS EXCLUSIVE 락).
