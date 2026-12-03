package com.company.skillplatform.external;

import com.company.skillplatform.wiki.domain.WikiKnowledgeCategory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExternalAutoPublishCategoryTest {
    @Test
    void matchesFilenameSubstringsInSpecifiedOrder() {
        assertEquals(WikiKnowledgeCategory.SKILL_TOOL, ExternalAutoPublishHandler.categoryForFile("团队技能使用文档_CONTEXT.md"));
        assertEquals(WikiKnowledgeCategory.PROJECT_CONTEXT, ExternalAutoPublishHandler.categoryForFile("研发-CoNtExT-RULES.MD"));
        assertEquals(WikiKnowledgeCategory.RULES, ExternalAutoPublishHandler.categoryForFile("发布-RuLeS-v2.md"));
        assertEquals(WikiKnowledgeCategory.INTERNAL_KNOWLEDGE, ExternalAutoPublishHandler.categoryForFile("SKILL.md"));
    }
}
