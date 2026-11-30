package com.company.skillplatform.agent.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class NonRoleQueryPolicyTest {
    @Test
    void preservesProtectedRoleRouting() {
        assertThat(NonRoleQueryPolicy.hints("兼职asdm开发角色的项目上下文", true, false)).isEmpty();
    }

    @Test
    void recognizesStrictSourceAndCombinedTasks() {
        assertThat(NonRoleQueryPolicy.hints("只看 FDE 专区，然后推荐适合后端开发的 Skill", false, false))
                .containsEntry("strictFde", true).containsEntry("sourcePolicy", "PLATFORM_ONLY")
                .containsEntry("requireBoth", true).containsEntry("stage", "BACKEND_CODING");
    }

    @Test
    void recognizesNaturalRecommendationsAndExclusions() {
        assertThat(NonRoleQueryPolicy.hints("我是测试工程师，有哪些 Skill 能帮我提高效率", false, false))
                .containsEntry("recommendation", true).containsEntry("stage", "TESTING");
        assertThat(NonRoleQueryPolicy.hints("不用推荐新 Skill，我只想知道已有 Skill 怎么用", false, false))
                .containsEntry("recommendation", false);
        assertThat(NonRoleQueryPolicy.hints("介绍一下 Skill 推荐流程", false, false))
                .containsEntry("recommendation", false);
    }

    @Test
    void anExcludedProjectContextDoesNotRequireARole() {
        assertThat(NonRoleQueryPolicy.withoutExcludedContext("想找些能帮我写接口的小工具，别只给我一堆项目资料"))
                .doesNotContain("项目资料");
        assertThat(NonRoleQueryPolicy.withoutExcludedContext("查看项目上下文，然后推荐适合后端开发的 Skill"))
                .contains("项目上下文");
    }

    @Test
    void preservesTheOriginalNamedSkillInCapabilityQuestions() {
        assertThat(NonRoleQueryPolicy.hints("不用推荐新 Skill，我只想知道示例生成器有没有支持批量处理", false, false))
                .containsEntry("exactSkillName", "示例生成器").containsEntry("requiresTask", true);
    }

    @Test
    void fixesPunctuationOnVerifiedLinksOnly() {
        var url = "/wiki/2?audience=PLATFORM&name=%28a%29";
        assertThat(AgentAnswerPresentation.cleanVerified("[原文](" + url + "。）) [别处](/wiki/6。)", Set.of(url)))
                .isEqualTo("[原文](" + url + ")。） [别处](/wiki/6。)");
    }
}
