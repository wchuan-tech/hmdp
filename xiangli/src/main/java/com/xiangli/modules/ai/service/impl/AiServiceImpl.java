package com.xiangli.modules.ai.service.impl;

import com.xiangli.modules.user.entity.User;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiangli.modules.ai.AiBulkhead;
import com.xiangli.modules.ai.AiClient;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.agent.AgentLoopFlow;
import com.xiangli.modules.ai.agent.FlowResult;
import com.xiangli.modules.ai.agent.PlanExecuteFlow;
import com.xiangli.modules.ai.embedding.ShopVectorIndexer;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.ai.dto.ChatLink;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.dto.ShopAiSummary;
import com.xiangli.modules.ai.router.AiIntentRouter;
import com.xiangli.modules.ai.router.AiRoute;
import com.xiangli.modules.content.entity.BlogComments;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.ai.service.IAiService;
import com.xiangli.modules.content.service.IBlogCommentsService;
import com.xiangli.modules.shop.service.IShopService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * AI 能力实现。
 * <p>
 * 三条设计原则：
 * <ol>
 *   <li><b>永远不抛给前端</b>：没有 Key、超时、格式异常都降级成兜底结果，用 {@code fallback} 标记；</li>
 *   <li><b>能缓存就缓存</b>：店铺评价摘要变化很慢，按店缓存 6 小时，省调用也省延迟；</li>
 *   <li><b>上下文要克制</b>：只喂最近/最热 N 条评价，每条截断，避免 token 爆炸。</li>
 * </ol>
 */
@Slf4j
@Service
public class AiServiceImpl implements IAiService {

    /** 店铺评价摘要缓存 key 前缀 */
    private static final String SUMMARY_KEY = "ai:shop:summary:";

    private static final String SYSTEM_DRAFT = """
            你是本地生活平台的探店编辑，擅长写短小、口语化的探店笔记。
            只输出 JSON，不要 Markdown 代码块，不要解释。格式：
            {"title":"不超过20字","content":"80到150字的中文正文"}""";

    private static final String SYSTEM_SUMMARY = """
            你是本地生活平台的评价分析助手。根据用户给出的店铺评价，总结这家店的优点和槽点。
            只输出 JSON，不要 Markdown 代码块，不要解释。格式：
            {"summary":"一句话总结，40字以内","pros":["优点1","优点2"],"cons":["槽点1"]}
            pros 和 cons 各最多 3 条，每条 20 字以内；没有槽点时 cons 返回空数组。
            只根据给出的评价归纳，不要编造没出现过的信息。""";

    @Resource
    private AiProperties aiProperties;

    @Resource
    private AiClient aiClient;

    @Resource
    private IShopService shopService;

    @Resource
    private IBlogCommentsService blogCommentsService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Resource
    private AiIntentRouter intentRouter;

    @Resource
    private AgentLoopFlow agentLoopFlow;

    @Resource
    private PlanExecuteFlow planExecuteFlow;

    @Resource
    private AiBulkhead aiBulkhead;

    @Resource
    private AiChatMemory aiChatMemory;

    @Resource
    private ShopVectorIndexer shopVectorIndexer;

    /** 对话时最多带多少条历史，太多会拖长首字节时间 */
    private static final int MAX_HISTORY = 10;
    /** 单条消息截断长度 */
    private static final int MAX_CONTENT_CHARS = 500;

    private static final String SYSTEM_CHAT = """
            你是「巷里」本地生活平台的探店助手，语气轻松、简洁。
            你能帮用户找店、判断某家店适不适合自己、解释优惠券和探店笔记怎么用。
            要求：
            1. 如果上下文里有【数据检索结果】，必须优先依据它回答，并带上店名和评分；
               里面写着「没有查到」时，就如实说没查到，并建议换个区域或关键词；
            2. 没有检索结果时，只根据对话信息和常识回答，不确定就直说「这个我不太确定」；
            3. 不要编造营业时间、价格、库存、优惠券面额；
            4. 提到检索结果里的店铺时，请原样写出店名（前端会自动把店名变成可点击链接），
               不要自己编 URL 或链接格式；
            5. 回答控制在 120 字以内，能分点就分点。""";

    /** 舱壁满时的回复：明确、可执行，不假装是模型在思考 */
    private static final String BUSY_REPLY = """
            现在问的人有点多，我先歇口气～稍等十几秒再问我，或者直接看看店铺详情里的「AI 点评摘要」。
            """;
    private static final String DEMO_REPLY = """
            我现在是演示模式（服务端没有配置模型 Key），所以只能给你指路：
            · 想看某家店的口碑，打开店铺详情点「AI 点评摘要」
            · 想写探店笔记，在写笔记页点「AI 帮我写」
            服务端设置 XIANGLI_AI_KEY 后重启，我就能正常聊天了。""";

    /** 检索最多返回几家，太多会挤占上下文 */
    private static final int SEARCH_LIMIT = 5;

    /** 抽取「区域 + 品类」时回看几条用户发言，用于承接上一轮的话题 */
    private static final int CONTEXT_WINDOW = 3;

    /** 问题里出现的行政区关键词，命中后用 area LIKE 过滤 */
    private static final List<String> AREA_WORDS = List.of(
            "临桂", "象山", "秀峰", "叠彩", "七星", "雁山", "阳朔", "灵川", "全州", "兴安", "荔浦", "平乐");

    /** 问题里出现的品类/菜品关键词，命中后用 name LIKE 过滤 */
    private static final List<String> KEYWORD_WORDS = List.of(
            "火锅", "烧烤", "咖啡", "奶茶", "日料", "西餐", "海鲜", "自助", "米粉", "螺蛳粉",
            "甜品", "KTV", "酒吧", "健身", "美发", "美甲", "足疗", "按摩", "亲子", "轰趴", "SPA");

    /** 品类词 -> tb_shop_type.id；命中后既按名字查也按分类查 */
    private static final Map<String, Long> TYPE_WORDS = Map.of(
            "ktv", 2L, "酒吧", 8L, "健身", 4L, "美发", 3L, "美甲", 10L,
            "足疗", 5L, "按摩", 5L, "spa", 6L, "亲子", 7L, "轰趴", 9L);

    /**
     * 属于「美食」大类、但库里可能没有同名店的细分品类。
     * <p>
     * 用户问「火锅店」时，库里只有湘菜、螺蛳粉、快餐这些——直接回「没查到」体验很差，
     * 退一步给同属美食类的高分店，并明确告知「这些不是火锅店」。
     */
    private static final List<String> FOOD_GENRE_WORDS = List.of(
            "火锅", "串串", "冒菜", "烧烤", "川菜", "湘菜", "粤菜", "烤鱼", "小龙虾",
            "日料", "西餐", "海鲜", "自助", "米粉", "螺蛳粉", "甜品", "咖啡", "奶茶");

    /**
     * 造数用的店铺名前缀（见 docs/data-scale-up.md）。
     * 检索时要排除，否则「评分最高的美食店」会推一堆 seedshop123 这种假数据。
     */
    private static final String SEED_NAME_PREFIX = "seedshop";

    // ---------------------------------------------------------------- 对话
    @Override
    public ChatReply chat(List<ChatMessage> messages, Long shopId, String mode, String rawConversationId) {
        List<ChatMessage> safe = sanitize(messages);
        if (safe.isEmpty()) {
            return new ChatReply("你好，我是巷里的探店助手。可以问我现在看的这家店值不值得去，"
                    + "或者「临桂区评分最高的火锅店是哪家」这种问题，我会去库里查。",
                    false, List.of(), List.of(), AiRoute.SIMPLE.name(), List.of());
        }

        // 服务端记忆开启时，历史以服务端为准，前端只贡献「最新一句话」；关闭时完全走原来的前端回放。
        String conversationId = StrUtil.trimToNull(rawConversationId);
        boolean memoryEnabled = conversationId != null && aiProperties.getMemory().isEnabled();
        String latestUser = lastUserText(safe);
        List<ChatMessage> history = memoryEnabled ? mergeHistory(conversationId, latestUser) : safe;

        // 先决定走哪条路：简单回答 / 单 Agent 循环 / Plan-And-Execute
        AiIntentRouter.Decision decision = intentRouter.decide(latestUser, mode);
        List<String> steps = new ArrayList<>();
        steps.add("路由：" + decision.route().label() + "（" + decision.reason() + "）");

        if (!aiProperties.usable()) {
            return new ChatReply(DEMO_REPLY, true, List.of(), List.of(), decision.route().name(), steps);
        }

        // 舱壁：拿不到许可立刻降级，不排队——排队会把 RT 越拖越长，还会占着 Tomcat 线程
        if (!aiBulkhead.tryAcquire()) {
            steps.add("舱壁已满（" + aiBulkhead.active() + "/" + aiBulkhead.maxConcurrent() + "），直接降级");
            return new ChatReply(BUSY_REPLY, true, List.of(), List.of(), decision.route().name(), steps);
        }

        try {
            Shop current = shopId == null ? null : shopService.getById(shopId);

            // 从最近几条用户发言里抽「区域 + 品类」查库，把结果作为上下文喂给模型。
            // 为什么要往前看几句：用户第二轮常只说「5 个人、人均 20」，主题还在上一句，
            // 只看最后一句就检索不到任何东西，回复里也就没有可点的店铺链接了。
            String area = null;
            String keyword = null;
            int used = 0;
            for (int i = history.size() - 1; i >= 0 && used < CONTEXT_WINDOW; i--) {
                if (!"user".equals(history.get(i).role())) {
                    continue;
                }
                used++;
                String text = history.get(i).content();
                if (area == null) {
                    area = firstHit(text, AREA_WORDS);
                }
                if (keyword == null) {
                    keyword = firstHit(text, KEYWORD_WORDS);
                }
            }
            boolean searched = shopId == null && (area != null || keyword != null);
            List<Shop> related = searched ? searchShops(area, keyword) : List.of();

            // 细分品类（火锅）库里没有同名店时，退一步给「美食」大类的高分店，并明确标注不是同类
            String fallbackNote = null;
            if (searched && related.isEmpty() && keyword != null) {
                Long typeId = FOOD_GENRE_WORDS.contains(keyword.toLowerCase()) ? 1L : TYPE_WORDS.get(keyword.toLowerCase());
                if (typeId != null) {
                    related = searchByType(area, typeId);
                    if (!related.isEmpty()) {
                        fallbackNote = "库里没有名字含「" + keyword + "」的店，下面是同属「"
                                + (typeId == 1L ? "美食" : "该品类") + "」的高分店，回答时必须说明它们不是"
                                + keyword + "店";
                    }
                }
            }

            // 语义补位：关键词命中不足 3 家时才走向量，省一次 embedding 调用
            related = mergeSemantic(related, latestUser, shopId == null);

            String context = buildChatSystem(current, related, searched, fallbackNote);
            List<ChatLink> links = new ArrayList<>();
            if (current != null) {
                links.add(toLink(current));
            }
            mergeLinks(links, related);

            // 复杂流程；规划失败（模型没按格式输出）时返回 null，退回简单回答
            FlowResult flow = switch (decision.route()) {
                case AGENT -> agentLoopFlow.run(history, context);
                case PLAN_EXECUTE -> planExecuteFlow.run(history, context);
                case SIMPLE -> null;
            };

            if (flow == null) {
                if (decision.route() != AiRoute.SIMPLE) {
                    steps.add("复杂流程没有产出结果，退回简单回答");
                }
                return remember(simpleReply(history, related, context, links, decision, steps),
                        memoryEnabled, conversationId, latestUser);
            }

            mergeLinks(links, flow.shops());
            steps.addAll(flow.steps());
            List<String> sources = collectSources(related, flow.shops());
            return remember(new ChatReply(flow.reply(), false, sources, links, decision.route().name(), steps),
                    memoryEnabled, conversationId, latestUser);
        } catch (Exception e) {
            log.warn("AI 对话失败，降级为提示语：{}", e.getMessage());
            return new ChatReply("我这会儿有点忙，稍后再试试？也可以先看看店铺详情里的「AI 点评摘要」。",
                    true, List.of(), List.of(), decision.route().name(), steps);
        } finally {
            aiBulkhead.release();
        }
    }

    /** 服务端历史 + 最新一句，再走一遍 sanitize 兜底（单条截断、条数上限） */
    private List<ChatMessage> mergeHistory(String conversationId, String latestUser) {
        List<ChatMessage> merged = new ArrayList<>(aiChatMemory.history(conversationId));
        if (StrUtil.isNotBlank(latestUser)) {
            boolean alreadyLast = !merged.isEmpty()
                    && "user".equals(merged.get(merged.size() - 1).role())
                    && latestUser.equals(merged.get(merged.size() - 1).content());
            if (!alreadyLast) {
                merged.add(new ChatMessage("user", latestUser));
            }
        }
        return sanitize(merged);
    }

    /**
     * 写入会话记忆。
     * <p>
     * 只有「模型真的答出来了」才写：降级回复（fallback=true）不写，
     * 否则下一轮模型会把「我这会儿有点忙」当成自己说过的话，越聊越乱。
     * 舱壁拒绝、无 Key、异常三条路径在调用本方法前就已 return，天然不落库。
     */
    ChatReply remember(ChatReply reply, boolean memoryEnabled, String conversationId, String latestUser) {
        if (memoryEnabled && reply != null && !reply.fallback()
                && StrUtil.isNotBlank(latestUser) && StrUtil.isNotBlank(reply.reply())) {
            aiChatMemory.addTurn(conversationId, latestUser, reply.reply());
        }
        return reply;
    }

    @Override
    public void clearConversation(String conversationId) {
        aiChatMemory.clear(conversationId);
    }
    /**
     * 关键词结果不足时，用向量检索补位。
     * <p>
     * 三条边界：命中 ≥ 3 家不走向量（省一次 embedding）；不在看单店时才算
     * （正在看某家店的问题不需要推荐别的店）；结果按 shopId 去重，总数仍限 5 家。
     * 向量检索内部已做超时与降级，这里拿到空列表就原样返回。
     */
    List<Shop> mergeSemantic(List<Shop> related, String query, boolean allowed) {
        if (!allowed || related.size() >= 3 || StrUtil.isBlank(query)) {
            return related;
        }
        List<Shop> semantic = shopVectorIndexer.lookup(query, SEARCH_LIMIT);
        if (semantic.isEmpty()) {
            return related;
        }
        List<Shop> merged = new ArrayList<>(related);
        for (Shop shop : semantic) {
            if (merged.size() >= SEARCH_LIMIT) {
                break;
            }
            if (merged.stream().noneMatch(item -> item.getId().equals(shop.getId()))) {
                merged.add(shop);
            }
        }
        return merged;
    }
    /** 简单流程：一次调用直接回答，保持原有行为不变 */
    private ChatReply simpleReply(List<ChatMessage> safe, List<Shop> related, String context,
                                  List<ChatLink> links, AiIntentRouter.Decision decision, List<String> steps) {
        List<Map<String, String>> payload = new ArrayList<>(safe.size() + 1);
        payload.add(Map.of("role", "system", "content", context));
        for (ChatMessage message : safe) {
            payload.add(Map.of("role", message.role(), "content", message.content()));
        }
        String reply = aiClient.chatMessages(payload).trim();
        List<String> sources = related.stream().map(Shop::getName).collect(Collectors.toList());
        return new ChatReply(reply, false, sources, links, decision.route().name(), steps);
    }

    /** 把工具/子任务触达的店铺并进链接列表（按 id 去重） */
    private void mergeLinks(List<ChatLink> links, List<Shop> shops) {
        for (Shop shop : shops) {
            ChatLink link = toLink(shop);
            if (links.stream().noneMatch(l -> l.id().equals(link.id()))) {
                links.add(link);
            }
        }
    }

    /** 参考来源 = 预检索结果 + 流程中查到的店铺，去重 */
    private List<String> collectSources(List<Shop> related, List<Shop> touched) {
        List<String> names = new ArrayList<>();
        for (Shop shop : related) {
            if (!names.contains(shop.getName())) {
                names.add(shop.getName());
            }
        }
        for (Shop shop : touched) {
            if (!names.contains(shop.getName())) {
                names.add(shop.getName());
            }
        }
        return names;
    }

    private static String lastUserText(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                return messages.get(i).content();
            }
        }
        return null;
    }

    /** 店铺 -> 前端可跳转的链接（路由与 app.js 的 #/shop/{id} 保持一致） */
    private ChatLink toLink(Shop shop) {
        return new ChatLink("shop", shop.getId(), shop.getName(), "#/shop/" + shop.getId());
    }

    @Override
    public boolean liveMode() {
        return aiProperties.usable();
    }

    /** 只保留 user/assistant、去空、截断、限制条数——前端传什么都别全信 */
    private List<ChatMessage> sanitize(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> list = new ArrayList<>();
        for (ChatMessage message : messages) {
            if (message == null || message.content() == null) {
                continue;
            }
            String content = message.content().trim();
            if (content.isEmpty()) {
                continue;
            }
            String role = "assistant".equals(message.role()) ? "assistant" : "user";
            list.add(new ChatMessage(role, StrUtil.maxLength(content, MAX_CONTENT_CHARS)));
        }
        if (list.size() > MAX_HISTORY) {
            return new ArrayList<>(list.subList(list.size() - MAX_HISTORY, list.size()));
        }
        return list;
    }

    /**
     * 按「区域 + 品类」做一次简单检索。
     * <p>
     * 没用向量检索：本地生活的问题基本都带这两个要素，SQL 过滤足够且可控、可解释。
     * 命中不了（比如只问「有什么好吃的」）就不检索，交给模型按常识回答。
     */
    private List<Shop> searchShops(String area, String keyword) {
        QueryWrapper<Shop> wrapper = new QueryWrapper<>();
        // 排除压测造的 5 万家假店，否则会推 seedshop123 这种结果
        wrapper.notLike("name", SEED_NAME_PREFIX);
        if (area != null) {
            wrapper.like("area", area);
        }
        if (keyword != null) {
            Long typeId = TYPE_WORDS.get(keyword.toLowerCase());
            if (typeId != null) {
                wrapper.and(w -> w.like("name", keyword).or().eq("type_id", typeId));
            } else {
                wrapper.like("name", keyword);
            }
        }
        wrapper.orderByDesc("score").orderByDesc("comments").last("LIMIT " + SEARCH_LIMIT);
        return shopService.list(wrapper);
    }

    /** 按分类兜底检索（用于「火锅店」这种库里没有同名店的细分品类） */
    private List<Shop> searchByType(String area, Long typeId) {
        QueryWrapper<Shop> wrapper = new QueryWrapper<>();
        wrapper.notLike("name", SEED_NAME_PREFIX);
        wrapper.eq("type_id", typeId);
        if (area != null) {
            wrapper.like("area", area);
        }
        wrapper.orderByDesc("score").orderByDesc("comments").last("LIMIT " + SEARCH_LIMIT);
        return shopService.list(wrapper);
    }

    /** 在问题里找第一个命中的词（忽略大小写） */
    private static String firstHit(String text, List<String> words) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        String lower = text.toLowerCase();
        for (String word : words) {
            if (lower.contains(word.toLowerCase())) {
                return word;
            }
        }
        return null;
    }

    /**
     * 系统提示词 + 上下文。
     * <p>
     * 两种情况：用户正在看某家店（shopId），或者问了一个带区域/品类的问题（检索结果）。
     */
    private String buildChatSystem(Shop current, List<Shop> related, boolean searched, String fallbackNote) {
        StringBuilder sb = new StringBuilder(SYSTEM_CHAT);

        if (current != null) {
            sb.append("\n用户当前正在浏览这家店：").append(current.getName())
                    .append("（").append(StrUtil.blankToDefault(current.getArea(), "商圈未知"))
                    .append("，人均 ").append(current.getAvgPrice() == null ? "未知" : current.getAvgPrice() + " 元")
                    .append("，评分 ").append(score10(current))
                    .append("，营业时间 ").append(StrUtil.blankToDefault(current.getOpenHours(), "未知"))
                    .append("）");
            return sb.toString();
        }

        if (!searched) {
            return sb.toString();
        }

        if (related.isEmpty()) {
            sb.append("\n【数据检索结果】按用户问题里的区域/品类条件，库里没有匹配的店铺，")
                    .append("请如实说明没查到，并建议换个区域或关键词，不要编造店名。");
            return sb.toString();
        }

        if (fallbackNote != null) {
            sb.append("\n注意：").append(fallbackNote).append("。\n");
        }

        sb.append("\n【数据检索结果】从库里按评分排序查到以下店铺，请优先据此回答：\n");
        for (Shop shop : related) {
            sb.append("- ").append(shop.getName())
                    .append("｜").append(StrUtil.blankToDefault(shop.getArea(), "商圈未知"))
                    .append("｜评分 ").append(score10(shop))
                    .append("｜人均 ").append(shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice() + " 元")
                    .append("｜").append(shop.getComments() == null ? 0 : shop.getComments()).append(" 条评价\n");
        }
        return sb.toString();
    }

    /** 库里 score 是 0~50 的整数，展示时换算成 5 分制 */
    private String score10(Shop shop) {
        return shop.getScore() == null ? "未知" : String.format("%.1f", shop.getScore() / 10.0);
    }

    // ---------------------------------------------------------------- 笔记草稿

    @Override
    public BlogDraft draftBlog(Long shopId, String keywords, String style) {
        Shop shop = shopId == null ? null : shopService.getById(shopId);
        if (shop == null) {
            return new BlogDraft("探店小记", "这家店暂时还没有开门营业。", true, "店铺不存在，已返回占位文案");
        }
        if (!aiProperties.usable()) {
            return templateDraft(shop, keywords, "未配置 AI Key，已用模板生成");
        }
        try {
            String answer = aiClient.chat(SYSTEM_DRAFT, buildDraftPrompt(shop, keywords, style));
            BlogDraft parsed = parseDraft(answer);
            if (parsed != null) {
                return parsed;
            }
            // 模型没按 JSON 返回：第一行当标题，剩下的当正文
            String[] lines = answer.split("\\R", 2);
            String title = StrUtil.blankToDefault(lines[0].trim(), shop.getName() + "探店");
            String content = lines.length > 1 ? lines[1].trim() : answer.trim();
            return new BlogDraft(StrUtil.maxLength(title, 20), content, true, "AI 未按 JSON 返回，已降级解析");
        } catch (Exception e) {
            log.warn("AI 生成笔记失败，降级为模板：{}", e.getMessage());
            return templateDraft(shop, keywords, "AI 调用失败，已用模板生成");
        }
    }

    private String buildDraftPrompt(Shop shop, String keywords, String style) {
        return """
                店铺名称：%s
                商圈：%s
                地址：%s
                人均：%s 元
                营业时间：%s
                评分：%s
                用户关键词：%s
                期望风格：%s
                """.formatted(
                StrUtil.blankToDefault(shop.getName(), "未知"),
                StrUtil.blankToDefault(shop.getArea(), "未知"),
                StrUtil.blankToDefault(shop.getAddress(), "未知"),
                shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice().toString(),
                StrUtil.blankToDefault(shop.getOpenHours(), "未知"),
                shop.getScore() == null ? "未知" : String.format("%.1f", shop.getScore() / 10.0),
                StrUtil.blankToDefault(keywords, "无"),
                StrUtil.blankToDefault(style, "轻松"));
    }

    private BlogDraft parseDraft(String answer) {
        String json = extractJson(answer);
        if (json == null) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            String title = root.path("title").asText("").trim();
            String content = root.path("content").asText("").trim();
            if (title.isEmpty() || content.isEmpty()) {
                return null;
            }
            return new BlogDraft(StrUtil.maxLength(title, 20), content, false, null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 没有 Key / 调用失败时的模板文案，保证页面始终有东西可填 */
    private BlogDraft templateDraft(Shop shop, String keywords, String note) {
        String title = StrUtil.maxLength(shop.getName() + "探店小记", 20);
        StringBuilder sb = new StringBuilder();
        sb.append("在").append(StrUtil.blankToDefault(shop.getArea(), "附近"))
                .append("逛到这家「").append(shop.getName()).append("」");
        if (shop.getAvgPrice() != null) {
            sb.append("，人均大概 ").append(shop.getAvgPrice()).append(" 元");
        }
        if (StrUtil.isNotBlank(shop.getOpenHours())) {
            sb.append("，营业时间是 ").append(shop.getOpenHours());
        }
        sb.append("。");
        if (StrUtil.isNotBlank(keywords)) {
            sb.append("这次想重点看看：").append(keywords).append("。");
        }
        sb.append("整体环境还算舒服，适合和朋友一起坐一坐。");
        return new BlogDraft(title, sb.toString(), true, note);
    }

    // ---------------------------------------------------------------- 评价摘要

    @Override
    public ShopAiSummary summarizeShop(Long shopId, boolean refresh) {
        Shop shop = shopId == null ? null : shopService.getById(shopId);
        if (shop == null) {
            return new ShopAiSummary("店铺不存在", List.of(), List.of(), true, false, 0);
        }

        if (!refresh) {
            ShopAiSummary cached = readCache(shopId);
            if (cached != null) {
                return cached;
            }
        }

        List<BlogComments> comments = blogCommentsService.query()
                .eq("shop_id", shopId)
                // 这里刻意不按 status 过滤：本项目历史数据的 status 取值不统一
                // （老评价是 0、造数是 1），按 1 过滤会把真实评价全部滤掉。
                // 真要支持「删除」语义，应该先统一定义 status，再在这里加条件。
                .orderByDesc("liked")
                .orderByDesc("create_time")
                .last("LIMIT " + aiProperties.getCommentLimit())
                .list();

        if (comments.isEmpty()) {
            return new ShopAiSummary("还没有足够的评价可以总结", List.of(), List.of(), true, false, 0);
        }

        if (!aiProperties.usable()) {
            return templateSummary(comments, "未配置 AI Key，已按评价条数统计");
        }

        try {
            String answer = aiClient.chat(SYSTEM_SUMMARY, buildSummaryPrompt(shop, comments));
            ShopAiSummary parsed = parseSummary(answer, comments.size());
            if (parsed != null) {
                writeCache(shopId, parsed);
                return parsed;
            }
            return templateSummary(comments, "AI 返回格式异常，已按评价条数统计");
        } catch (Exception e) {
            log.warn("AI 总结评价失败，降级为统计：{}", e.getMessage());
            return templateSummary(comments, "AI 调用失败，已按评价条数统计");
        }
    }

    private String buildSummaryPrompt(Shop shop, List<BlogComments> comments) {
        String list = comments.stream()
                .map(c -> "- " + StrUtil.maxLength(StrUtil.blankToDefault(c.getContent(), ""), aiProperties.getCommentMaxChars()))
                .collect(Collectors.joining("\n"));
        return """
                店铺：%s（人均 %s 元）
                评价共 %d 条：
                %s
                """.formatted(
                StrUtil.blankToDefault(shop.getName(), "未知"),
                shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice().toString(),
                comments.size(),
                list);
    }

    private ShopAiSummary parseSummary(String answer, int commentCount) {
        String json = extractJson(answer);
        if (json == null) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            String summary = root.path("summary").asText("").trim();
            if (summary.isEmpty()) {
                return null;
            }
            return new ShopAiSummary(summary, readStringArray(root.path("pros")),
                    readStringArray(root.path("cons")), false, false, commentCount);
        } catch (Exception e) {
            return null;
        }
    }

    private List<String> readStringArray(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                String text = item.asText("").trim();
                if (!text.isEmpty()) {
                    list.add(text);
                }
            });
        }
        return list;
    }

    /** 兜底摘要：不编造观点，只给出统计与点赞最高的原文片段 */
    private ShopAiSummary templateSummary(List<BlogComments> comments, String note) {
        String summary = "共 " + comments.size() + " 条评价（" + note + "）";
        List<String> pros = comments.stream()
                // 过滤掉「1」「好」这种没有信息量的短评，兜底文案至少要是句人话
                .filter(c -> StrUtil.isNotBlank(c.getContent()) && c.getContent().trim().length() >= 4)
                .limit(2)
                .map(c -> StrUtil.maxLength(c.getContent().trim(), 30))
                .collect(Collectors.toList());
        return new ShopAiSummary(summary, pros, List.of(), true, false, comments.size());
    }

    // ---------------------------------------------------------------- 缓存

    private ShopAiSummary readCache(Long shopId) {
        try {
            String json = stringRedisTemplate.opsForValue().get(SUMMARY_KEY + shopId);
            if (StrUtil.isBlank(json)) {
                return null;
            }
            ShopAiSummary cached = objectMapper.readValue(json, ShopAiSummary.class);
            return new ShopAiSummary(cached.summary(), cached.pros(), cached.cons(),
                    cached.fallback(), true, cached.commentCount());
        } catch (Exception e) {
            log.warn("读取 AI 摘要缓存失败：{}", e.getMessage());
            return null;
        }
    }

    private void writeCache(Long shopId, ShopAiSummary summary) {
        try {
            stringRedisTemplate.opsForValue().set(SUMMARY_KEY + shopId,
                    objectMapper.writeValueAsString(summary),
                    aiProperties.getSummaryCacheSeconds(), TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("写入 AI 摘要缓存失败：{}", e.getMessage());
        }
    }

    /** 从模型输出里截出 JSON 对象，兼容「前后带解释」或「带 ``` 代码块」的情况 */
    private String extractJson(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return text.substring(start, end + 1);
    }
}
