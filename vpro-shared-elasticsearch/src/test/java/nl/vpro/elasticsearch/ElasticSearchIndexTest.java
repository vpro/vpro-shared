package nl.vpro.elasticsearch;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ElasticSearchIndexTest {

    static class OtherIndex extends ElasticSearchIndex {
        OtherIndex() {
            super("other", "/other.json");
        }
    }

    @Test
    void equalsSameClass() {
        ElasticSearchIndex a = ElasticSearchIndex.builder().indexName("a").build();
        ElasticSearchIndex b = ElasticSearchIndex.builder().indexName("a").build();
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    void notEqualsOtherClass() {
        ElasticSearchIndex a = ElasticSearchIndex.builder().indexName("a").build();
        assertThat(a).isNotEqualTo(new OtherIndex());
        assertThat(new OtherIndex()).isNotEqualTo(a);
        assertThat(a).isNotEqualTo(null);
    }
}
