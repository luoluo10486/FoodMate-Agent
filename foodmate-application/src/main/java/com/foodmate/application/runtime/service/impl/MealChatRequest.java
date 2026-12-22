package com.foodmate.application.runtime.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.regex.Pattern;

/** 聊天入口的单餐记录和当日热量查询。只将明确的请求转换为工具参数。 */
record MealChatRequest(JsonNode writer, LocalDate calorieDate) {
    private static final Map<String, String> MEALS =
            Map.of(
                    "早餐",
                    "breakfast",
                    "午餐",
                    "lunch",
                    "晚餐",
                    "dinner",
                    "早饭",
                    "breakfast",
                    "午饭",
                    "lunch",
                    "晚饭",
                    "dinner");
    private static final Pattern MEAL =
            Pattern.compile(
                    "(?:请)?(?:帮我|给我)?(?:记录一下|记录|记一下|记下|记一笔)?[，,]?(?:今天|今日)?(?:的)?(早餐|午餐|晚餐|早饭|午饭|晚饭)(?:我)?(?:吃了|喝了|是|[：:])?(.+)");
    private static final Pattern GRAMS =
            Pattern.compile("([0-9]{1,4}(?:\\.[0-9]{1,2})?)(?:克|[gG])");
    private static final Pattern FOOD = Pattern.compile("[\\p{IsHan}]{1,20}");
    private static final Pattern TODAY =
            Pattern.compile(
                    "(?:请)?(?:帮我)?(?:查一下|查询|统计一下|统计|看看)?(?:我)?(?:今天|今日)(?:我)?(?:的)?(?:总共|一共|总计|共)?(?:摄入了?|吃了?)?(?:多少)?(?:总)?(?:热量|卡路里|大卡)(?:是?多少|有多少)?[？?]?");
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    static MealChatRequest parse(
            String message, String previous, Instant now, ObjectMapper mapper) {
        String text = message.replaceAll("\\s+", "").replaceFirst("[。！!]$", "");
        if (TODAY.matcher(text).matches()) {
            // 固化用户所在时区的自然日，重试和跨午夜派发仍查询同一天。
            return new MealChatRequest(null, now.atZone(ZONE).toLocalDate());
        }
        var reply = GRAMS.matcher(text.replaceFirst("^(?:其实是|改成|改为|是)", ""));
        if (reply.matches()) {
            if (previous == null) return askForMeal(mapper);
            try {
                JsonNode draft = mapper.readTree(previous);
                if (draft.path("items").isArray()
                        && draft.path("items").size() == 1
                        && draft.path("items").get(0).hasNonNull("name")) {
                    return record(
                            mapper,
                            draft.path("meal_type").asText(),
                            draft.path("meal_time").asText(),
                            draft.path("items").get(0).path("name").asText(),
                            reply.group(1));
                }
                return askForMeal(mapper);
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("无法读取上一轮饮食草稿", error);
            }
        }
        var meal = MEAL.matcher(text);
        if (!meal.matches() || !(text.contains("记") || text.contains("吃了") || text.contains("喝了")))
            return new MealChatRequest(null, null);
        String food = meal.group(2);
        var grams = GRAMS.matcher(food);
        String amount = null;
        if (grams.find() && (grams.start() == 0 || grams.end() == food.length())) {
            amount = grams.group(1);
            food = grams.replaceFirst("");
        }
        if (!FOOD.matcher(food).matches()
                || food.matches(".*(和|还有|以及|一杯|一个|两个|一碗|多少|了吗|热量|不想|不要).*"))
            return ask(mapper, null, "请一次记录一种食物，例如「早餐吃了燕麦 100 克」。");
        return record(mapper, MEALS.get(meal.group(1)), now.toString(), food, amount);
    }

    private static MealChatRequest record(
            ObjectMapper mapper, String type, String time, String food, String amount) {
        ObjectNode input = mapper.createObjectNode().put("meal_type", type).put("meal_time", time);
        ObjectNode item = input.putArray("items").addObject().put("name", food).put("unit", "g");
        BigDecimal grams = amount == null ? BigDecimal.ZERO : new BigDecimal(amount);
        if (grams.signum() <= 0) return ask(mapper, input, food + "吃了多少克？");
        item.put("amount", grams);
        return new MealChatRequest(mapper.createObjectNode().set("input", input), null);
    }

    private static MealChatRequest askForMeal(ObjectMapper mapper) {
        return ask(mapper, null, "要记录哪一餐、哪种食物？请一起告诉我份量。");
    }

    private static MealChatRequest ask(ObjectMapper mapper, ObjectNode draft, String question) {
        ObjectNode request = mapper.createObjectNode().put("clarification_question", question);
        if (draft != null) request.set("details", draft);
        return new MealChatRequest(request, null);
    }
}
