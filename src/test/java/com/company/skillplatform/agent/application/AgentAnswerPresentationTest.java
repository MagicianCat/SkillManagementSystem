package com.company.skillplatform.agent.application;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AgentAnswerPresentationTest {
    @Test void repairsOrAddsTheServerProvidedPaginationLink() {
        String url = "/agent?catalogRun=run&catalogId=c123";
        var catalogs = java.util.Map.of(url,"ASDM 工具包目录（7 项）");
        assertThat(AgentAnswerPresentation.withCatalogLinks("[目录]("+url+"（共) 7 项",catalogs))
                .isEqualTo("[目录]("+url+") 7 项");
        assertThat(AgentAnswerPresentation.withCatalogLinks("[第 2 页](http://localhost:5173"+url+"&page=1)",catalogs))
                .contains("[第 2 页]("+url+"&catalogPage=1)");
        assertThat(AgentAnswerPresentation.withCatalogLinks("共有 7 项。",catalogs))
                .contains("[ASDM 工具包目录（7 项）]("+url+")");
    }

    @Test void removesDisplayedIdentifiersAndKeepsCitationTargets() {
        String answer = AgentAnswerPresentation.clean("""
                FDE_WIKI：见《流程规范》（Wiki #256），documentId=256，externalRoleIds=[26, 58]。
                [查看原文](http://localhost/wiki?documentId=256&audience=PLATFORM)
                下载：`http://localhost/asdm-tools/download/13`
                请覆盖 3 个边界场景。
                """);
        assertThat(answer).contains("FDE 专区","请覆盖 3 个边界场景。",
                "[查看原文](http://localhost/wiki?documentId=256&audience=PLATFORM)",
                "[下载工具包](http://localhost/asdm-tools/download/13)")
                .doesNotContain("FDE_WIKI","Wiki #256","externalRoleIds");
        assertThat(AgentAnswerPresentation.clean(answer)).isEqualTo(answer);
    }
}
