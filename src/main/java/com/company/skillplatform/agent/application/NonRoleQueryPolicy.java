package com.company.skillplatform.agent.application;

import java.util.LinkedHashMap;
import java.util.Map;
import com.company.skillplatform.knowledge.application.RoleNameMatcher;

/** Recognizes explicit constraints and a small set of useful discovery hints. */
public final class NonRoleQueryPolicy {
    private NonRoleQueryPolicy() {}

    static Map<String,Object> hints(String question, boolean protectedRole, boolean priorNonRole) {
        var hints=new LinkedHashMap<String,Object>();
        if(protectedRole)return hints;
        String text=RoleNameMatcher.normalize(question);
        boolean fde=text.matches("(?s).*(?<![a-z0-9_])fde(?![a-z0-9_]).*");
        boolean strictFde=fde&&text.matches("(?s).*(?:只看|只查|只用|仅看|仅查|仅限|只在|仅在|只允许).*");
        boolean platformOnly=text.matches("(?s).*(?:只|仅)(?:用|查|看|限|在).{0,12}(?:研枢|平台知识库|平台wiki).*");
        boolean recommend=recommendation(text);
        boolean enterprise=text.matches("(?s).*(?:公司|企业|内部资料|内部规范|值班交接).*");
        boolean skill=text.matches("(?s).*(?:skill|技能).*");
        boolean practice=text.matches("(?s).*(?:踩坑经验|接入经验|实践经验).*");
        var target=java.util.regex.Pattern.compile("(?:只想知道|想确认|确认一下)\\s*([^，。？?,]{2,70}?)(?:有没有支持|是否支持|能不能|可不可以)").matcher(question);
        String exactSkillName=skill&&!recommend&&target.find()?target.group(1).strip():null;
        if(exactSkillName!=null)hints.put("exactSkillName",exactSkillName);
        hints.put("enabled",true);
        hints.put("explicitNonRole",fde||platformOnly||recommend||enterprise||skill||practice||priorNonRole);
        hints.put("requiresTask",fde||platformOnly||recommend||enterprise||practice||priorNonRole||exactSkillName!=null);
        hints.put("fde",fde);
        hints.put("strictFde",strictFde);
        hints.put("sourcePolicy",strictFde||platformOnly?"PLATFORM_ONLY":"DEFAULT");
        hints.put("recommendation",recommend);
        hints.put("priorNonRole",priorNonRole);
        hints.put("requireBoth",fde&&recommend&&text.matches("(?s).*(?:然后|再推荐|并推荐|同时推荐).*"));
        String stage=stage(text);
        if(stage!=null)hints.put("stage",stage);
        return hints;
    }

    static boolean recommendation(String text){
        if(text.matches("(?s).*(?:不(?:用|要|需要)|无需|请勿|禁止|别)(?:给我|再|额外|主动){0,2}推荐.*"))return false;
        if(text.matches("(?s).*(?:什么是|介绍一下|解释一下).{0,12}(?:skill 推荐|推荐流程|推荐机制).*"))return false;
        return text.matches("(?s).*(?:推荐|帮我挑|有什么.{0,18}(?:skill|技能|现成)|有哪些.{0,20}(?:skill|技能)|想找.{0,28}(?:skill|技能|工具)|帮我找.{0,28}(?:skill|技能)).*");
    }

    static String withoutExcludedContext(String text) {
        if(!recommendation(text))return text;
        return text.replaceAll("(?:别|不要|无需)(?:只)?(?:给我|提供|列出|查询|查找)[^，,。；;？?]{0,18}(?:项目资料|项目背景|项目上下文)", "");
    }

    static String stage(String text){
        if(text.matches("(?s).*(?:需求.{0,14}设计.{0,14}编码|全流程).*"))return null;
        if(text.matches("(?s).*(?:测试工程师|接口测试|通用测试|测试效率).*"))return "TESTING";
        if(text.matches("(?s).*(?:后端开发|后端编码|服务端开发).*"))return "BACKEND_CODING";
        return null;
    }
}
