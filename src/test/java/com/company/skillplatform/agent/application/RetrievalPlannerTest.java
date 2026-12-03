package com.company.skillplatform.agent.application;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RetrievalPlannerTest {
    @Test void roleOverviewIncludesAllResourceKinds() {
        assertThat(RetrievalPlanner.roleCatalogTasks(26, "@")).isEmpty();
        var explicit = RetrievalPlanner.roleCatalogTasks(26, "@的工具和上下文、技能");
        assertThat(explicit).extracting(RetrievalPlanner.Task::resourceKind)
                .containsExactly("DOCUMENT", "ASDM-TOOL", "SKILL");
        assertThat(explicit).extracting(RetrievalPlanner.Task::strategy).containsOnly("CATALOG");
        assertThat(explicit.get(0).category()).isEqualTo("PROJECT_CONTEXT");
        assertThat(RetrievalPlanner.roleCatalogTasks(26, "@的工具和上下文")).isEmpty();
        assertThat(RetrievalPlanner.roleCatalogTasks(26, "@的工具和上下文、技能，不要列技能")).isEmpty();
    }

    @Test void fastCatalogMasksRoleNameAndDefersAnalysis() {
        var resolver = mock(QueryEntityResolver.class);
        var planner = new RetrievalPlanner(resolver, mock(RetrievalPlanStore.class), true);
        String role = "兼职asdm开发角色";
        String catalog = "查一下" + role + "的项目上下文";
        String analysis = "分析一下" + role + "的项目上下文";
        when(resolver.resolve(5, "USER_VISIBLE", catalog))
                .thenReturn(List.of(new QueryEntityResolver.Mention(62, role, "source-a", 3, 3 + role.length())));
        when(resolver.resolve(5, "USER_VISIBLE", analysis))
                .thenReturn(List.of(new QueryEntityResolver.Mention(62, role, "source-a", 4, 4 + role.length())));

        assertThat(planner.fastCatalog(5, "USER_VISIBLE", catalog).orElseThrow().task())
                .isEqualTo(new RetrievalPlanner.Task("t1", 62, "DOCUMENT", "PROJECT_CONTEXT"));
        assertThat(planner.fastCatalog(5, "USER_VISIBLE", analysis)).isEmpty();

        when(resolver.resolve(5, "USER_VISIBLE", catalog)).thenReturn(List.of(
                new QueryEntityResolver.Mention(62, role, "source-a", 3, 3 + role.length()),
                new QueryEntityResolver.Mention(63, role, "source-b", 3, 3 + role.length())));
        assertThat(planner.fastCatalog(5, "USER_VISIBLE", catalog)).isEmpty();
    }

    @Test void directCatalogFindsRoleAndResourceWordsInEitherOrder() {
        var resolver = mock(QueryEntityResolver.class);
        var planner = new RetrievalPlanner(resolver, mock(RetrievalPlanStore.class), true);
        String role = "兼职asdm开发角色";
        when(resolver.resolve(eq(5L), eq("USER_VISIBLE"), contains(role))).thenAnswer(invocation -> {
            String text = invocation.getArgument(2);
            int start = text.indexOf(role);
            return List.of(new QueryEntityResolver.Mention(62, role, "source-a", start, start + role.length()));
        });

        for (String question : List.of("帮我找下" + role + "的全部skill", "有哪些技能可以看？是" + role + "的",
                "我想查" + role + "，麻烦列下 SKILLS 谢谢")) {
            assertThat(planner.directCatalog(5, "USER_VISIBLE", question).orElseThrow().tasks())
                    .extracting(RetrievalPlanner.Task::resourceKind).containsExactly("SKILL");
        }
        assertThat(planner.directCatalog(5, "USER_VISIBLE", "看一下" + role + "的文档和工具集").orElseThrow().tasks())
                .extracting(RetrievalPlanner.Task::resourceKind).containsExactly("DOCUMENT", "ASDM-TOOL");
        assertThat(planner.directCatalog(5, "USER_VISIBLE", "所有资料都给我，" + role).orElseThrow().tasks())
                .extracting(RetrievalPlanner.Task::resourceKind).containsExactly("DOCUMENT", "ASDM-TOOL", "SKILL");
        assertThat(planner.directCatalog(5, "USER_VISIBLE", role)).isEmpty();
        assertThat(planner.directCatalog(5, "USER_VISIBLE", "有哪些技能")).isEmpty();

        when(resolver.resolve(5, "USER_VISIBLE", role+"的技能")).thenReturn(List.of(
                new QueryEntityResolver.Mention(62, role, "source-a", 0, role.length()),
                new QueryEntityResolver.Mention(63, role, "source-b", 0, role.length())));
        assertThat(planner.directCatalog(5, "USER_VISIBLE", role+"的技能")).isEmpty();
    }

    @Test void mixedRequestKeepsWikiAndRecommendationScopesIndependent() {
        var resolver=mock(QueryEntityResolver.class);
        var store=mock(RetrievalPlanStore.class);
        var role=new QueryEntityResolver.Mention(26,"投监项目组","platform-a",1,6);
        when(resolver.resolve(eq(5L),eq("USER_VISIBLE"),contains("投监项目组"))).thenReturn(List.of(role));
        var planner=new RetrievalPlanner(resolver,store,true);

        var result=planner.plan("run",5,"USER_VISIBLE","找投监项目组的上下文，再推荐一些适合后端开发的 Skill。").orElseThrow();

        assertThat(result.strategy()).isEqualTo("MIXED");
        assertThat(result.tasks()).containsExactly(
                new RetrievalPlanner.Task("t1",26,"DOCUMENT","PROJECT_CONTEXT"),
                new RetrievalPlanner.Task("t2",0,"RECOMMEND",null,"BACKEND_CODING"));
    }

    @Test void negativeRecommendationDoesNotGrantRecommendationCapability() {
        var resolver=mock(QueryEntityResolver.class);
        when(resolver.resolve(eq(5L),eq("USER_VISIBLE"),anyString()))
                .thenReturn(List.of(new QueryEntityResolver.Mention(26,"投监项目组","platform-a",1,6)));
        var planner=new RetrievalPlanner(resolver,mock(RetrievalPlanStore.class),true);
        var result=planner.plan("run",5,"USER_VISIBLE","找投监项目组的上下文，不要推荐后端开发的 Skill").orElseThrow();
        assertThat(result.tasks()).noneMatch(task->"RECOMMEND".equals(task.resourceKind()));
    }
    @Test void comparisonAcceptsRoleNamesContainingAnalysisAndPreservesMentionOrder() {
        var resolver=mock(QueryEntityResolver.class);
        when(resolver.resolve(eq(5L),eq("USER_VISIBLE"),contains("比较"))).thenReturn(List.of(
                new QueryEntityResolver.Mention(21,"数据分析工程师","platform-a",8,15),
                new QueryEntityResolver.Mention(26,"投监项目组","platform-a",2,7)));
        var planner=new RetrievalPlanner(resolver,mock(RetrievalPlanStore.class),true);
        var result=planner.plan("run",5,"USER_VISIBLE","比较投监项目组和数据分析工程师的上下文").orElseThrow();
        assertThat(result.tasks()).containsExactly(
                new RetrievalPlanner.Task("t1",26,"DOCUMENT","PROJECT_CONTEXT"),
                new RetrievalPlanner.Task("t2",21,"DOCUMENT","PROJECT_CONTEXT"));
    }
    @Test void asdmInRoleNameDoesNotChangeRequestedResourceType() {
        var resolver=mock(QueryEntityResolver.class);
        String role="兼职asdm开发角色";
        when(resolver.resolve(eq(5L),eq("USER_VISIBLE"),contains(role)))
                .thenReturn(List.of(new QueryEntityResolver.Mention(26,role,"RDNexus",5,5+role.length())));
        var planner=new RetrievalPlanner(resolver,mock(RetrievalPlanStore.class),true);
        var wiki=planner.plan("run",5,"USER_VISIBLE","帮我查一下兼职asdm开发角色的上下文").orElseThrow();
        assertThat(wiki.strategy()).isEqualTo("CATALOG");
        assertThat(wiki.task()).isEqualTo(new RetrievalPlanner.Task("t1",26,"DOCUMENT","PROJECT_CONTEXT"));
        var tool=planner.plan("run",5,"USER_VISIBLE","帮我查一下兼职asdm开发角色的ASDM工具包").orElseThrow();
        assertThat(tool.task().resourceKind()).isEqualTo("ASDM-TOOL");
    }
    @Test void explicitSingleRoleContextAnalysisDoesNotRequireClarification() {
        var resolver=mock(QueryEntityResolver.class);
        String role="兼职asdm开发角色";
        when(resolver.resolve(eq(5L),eq("USER_VISIBLE"),contains(role)))
                .thenReturn(List.of(new QueryEntityResolver.Mention(26,role,"RDNexus",4,4+role.length())));
        var planner=new RetrievalPlanner(resolver,mock(RetrievalPlanStore.class),true);
        var result=planner.plan("run",5,"USER_VISIBLE","分析一下兼职asdm开发角色的项目上下文").orElseThrow();
        assertThat(result.strategy()).isEqualTo("SEMANTIC");
        assertThat(result.task()).isEqualTo(new RetrievalPlanner.Task("t1",26,"DOCUMENT","PROJECT_CONTEXT"));
    }
}
