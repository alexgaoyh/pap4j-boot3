package cn.net.pap.elasticsearch;

import cn.net.pap.elasticsearch.config.ElasticsearchProperties;
import cn.net.pap.elasticsearch.dto.EsSearchRequest;
import cn.net.pap.elasticsearch.dto.EsSearchResult;
import cn.net.pap.elasticsearch.service.EsSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 拼音同音检索高亮验证。
 * <p>
 * 查询通过 {@code title.pinyin} 子字段召回同音错字文档；ES 在拼音子字段上生成高亮时，
 * 返回的片段是原文中文而非拼音，但 highlight key 仍为 {@code title.pinyin}。
 * 后端不做 key 归一化，由前端按 {@code highlight[field] ?? highlight[field + ".pinyin"]}
 * 决定使用精确字段高亮还是拼音字段高亮。
 * </p>
 * <p>
 * 连接参数：-Des.uri=... -Des.username=... -Des.password=...，未配置时跳过。
 * </p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class EsPinyinHighlightTest {

    private static final String TEST_INDEX = "pap_es_pinyin_highlight_test";

    private static final String ES_URI = System.getProperty("es.uri", "");

    private static final String ES_USERNAME = System.getProperty("es.username", "");

    private static final String ES_PASSWORD = System.getProperty("es.password", "");

    private RestClient restClient;

    private EsSearchService esSearchService;

    @BeforeAll
    void setUp() throws IOException {
        Assumptions.assumeTrue(!ES_URI.isBlank(), "Elasticsearch is not configured, skip tests");

        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(AuthScope.ANY,
                new UsernamePasswordCredentials(ES_USERNAME, ES_PASSWORD));

        restClient = RestClient.builder(HttpHost.create(ES_URI))
                .setHttpClientConfigCallback(b -> b.setDefaultCredentialsProvider(credentialsProvider))
                .build();

        Assumptions.assumeTrue(isEsReachable(), "Elasticsearch is not reachable, skip tests");

        esSearchService = new EsSearchService(restClient, new ObjectMapper(), new ElasticsearchProperties());

        deleteIndex();
        Request create = new Request("PUT", "/" + TEST_INDEX);
        create.setJsonEntity("""
                {
                  "settings": {
                    "number_of_shards": 1,
                    "number_of_replicas": 0,
                    "analysis": {
                      "filter": {
                        "pinyin_transform": { "type": "icu_transform", "id": "Han-Latin; Latin-ASCII" }
                      },
                      "analyzer": {
                        "pinyin_analyzer": {
                          "type": "custom",
                          "tokenizer": "standard",
                          "filter": ["lowercase", "pinyin_transform"]
                        }
                      }
                    }
                  },
                  "mappings": {
                    "properties": {
                      "title": {
                        "type": "text",
                        "fields": {
                          "pinyin": {
                            "type": "text",
                            "analyzer": "pinyin_analyzer",
                            "search_analyzer": "pinyin_analyzer"
                          }
                        }
                      }
                    }
                  }
                }
                """);
        restClient.performRequest(create);

        Request putDoc = new Request("PUT", "/" + TEST_INDEX + "/_doc/1?refresh=true");
        putDoc.setJsonEntity("{\"title\":\"将进酒\"}");
        restClient.performRequest(putDoc);
    }

    @AfterAll
    void tearDown() throws IOException {
        if (restClient != null) {
            deleteIndex();
            restClient.close();
        }
    }

    @Test
    void testPinyinFieldReturnsOriginalTextHighlight() {
        EsSearchRequest request = EsSearchRequest.search()
                .indexName(TEST_INDEX)
                .keyword("将金酒")
                .keywordFields(List.of("title", "title.pinyin"));
        request.setHighlight(new EsSearchRequest.Highlight()
                .fields(List.of("title", "title.pinyin"))
                .preTag("<em>")
                .postTag("</em>"));

        EsSearchResult result = esSearchService.search(request);

        assertThat(result.getTotal()).isEqualTo(1L);
        EsSearchResult.HitRow hit = result.getHitRows().get(0);
        assertThat(hit.getSource()).containsEntry("title", "将进酒");

        Map<String, List<String>> highlight = hit.getHighlight();
        assertThat(highlight).containsKey("title.pinyin").doesNotContainKey("title");
        String html = String.join("", highlight.get("title.pinyin"));
        assertThat(html).contains("<em>");
        assertThat(html.replaceAll("<[^>]+>", "")).isEqualTo("将进酒");

        assertThat((Map<String, List<String>>) result.getRows().get(0).get("highlight"))
                .containsKey("title.pinyin")
                .doesNotContainKey("title");
    }

    private boolean isEsReachable() {
        try {
            restClient.performRequest(new Request("GET", "/"));
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private void deleteIndex() throws IOException {
        try {
            restClient.performRequest(new Request("DELETE", "/" + TEST_INDEX));
        } catch (IOException e) {
            // 索引不存在时忽略
        }
    }

}
