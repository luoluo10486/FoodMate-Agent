package com.foodmate.application.runtime.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.food.service.NutritionUnitNormalizer;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.regex.Pattern;

/** 聊天入口的单餐记录和当日热量查询。只将明确的请求转换为工具参数。 */
record MealChatRequest(JsonNode writer, LocalDate calorieDate) {
    private static final int MAX_ITEMS = 10;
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
    private static final Pattern PORTION =
            Pattern.compile(
                    "([0-9]{1,4}(?:\\.[0-9]{1,2})?|[一二两三四五六七八九十半])(杯|个|枚|片|根|份|毫升|[mM][lL])");
    private static final String CHINESE_AMOUNTS = "一二三四五六七八九十";
    private static final Pattern FOOD = Pattern.compile("[\\p{IsHan}]{1,20}");
    private static final Pattern ITEM_SEPARATOR = Pattern.compile("还有|以及|和|[、，,]");
    private static final Pattern INVALID_FOOD =
            Pattern.compile(".*(一杯|一个|两个|一碗|一份|多少|了吗|热量|不想|不要).*");
    private static final Pattern TODAY =
            Pattern.compile(
                    "(?:请)?(?:帮我)?(?:查一下|查询|统计一下|统计|看看)?(?:我)?(?:今天|今日)(?:我)?(?:的)?(?:总共|一共|总计|共)?(?:摄入了?|吃了?)?(?:多少)?(?:总)?(?:热量|卡路里|大卡)(?:是?多少|有多少)?[？?]?");
    private static final Pattern COMBINED =
            Pattern.compile(
                    "(.+?)[，,。；;]?(?:然后|再|并|顺便|，|,)(?:帮我)?(?:查一下|查查|查询|看看|统计|分析)(?:今天|今日|当天)(?:的)?(?:总)?(?:摄入(?:量|情况)?|热量|卡路里)(?:多少)?[，,。；;]?(?:然后|再|并|顺便|，|,)(?:帮我)?(?:推荐|建议)(?:一下)?(?:今天的)?晚餐[？?]?");
    private static final Pattern CALORIE_GOAL =
            Pattern.compile(
                    "[，,；;](?:全天|当日|今天|每日)?(?:热量)?目标(?:是|为)?([1-9][0-9]{0,3})(?:千卡|大卡|kcal)$");
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    static MealChatRequest parse(
            String message, String previous, Instant now, ObjectMapper mapper) {
        String text = message.replaceAll("\\s+", "").replaceFirst("[。！!]$", "");
        var goal = CALORIE_GOAL.matcher(text);
        boolean hasGoal = goal.find();
        var combined = COMBINED.matcher(hasGoal ? text.substring(0, goal.start()) : text);
        if (combined.matches()) {
            MealChatRequest meal =
                    parse(combined.group(1).replaceFirst("[，,。；;]$", ""), null, now, mapper);
            if (meal.writer() instanceof ObjectNode writer) {
                writer.put("recommend_dinner", true);
                if (hasGoal) writer.put("daily_target_kcal", Integer.parseInt(goal.group(1)));
                return new MealChatRequest(writer, now.atZone(ZONE).toLocalDate());
            }
        }
        if (TODAY.matcher(text).matches()) {
            // 固化用户所在时区的自然日，重试和跨午夜派发仍查询同一天。
            return new MealChatRequest(null, now.atZone(ZONE).toLocalDate());
        }
        var reply = GRAMS.matcher(text.replaceFirst("^(?:其实是|改成|改为|是)", ""));
        if (reply.matches()) {
            return applyAmount(previous, new BigDecimal(reply.group(1)), mapper);
        }
        var meal = MEAL.matcher(text);
        if (!meal.matches()
                || !(text.contains("记") || text.contains("吃了") || text.contains("喝了"))) {
            return new MealChatRequest(null, null);
        }
        return parseMeal(MEALS.get(meal.group(1)), now, meal.group(2), mapper);
    }

    private static MealChatRequest parseMeal(
            String mealType, Instant mealTime, String foods, ObjectMapper mapper) {
        String[] entries = ITEM_SEPARATOR.split(foods, -1);
        if (entries.length > MAX_ITEMS) {
            return ask(mapper, null, "一次最多记录 10 种食物，请分开记录。");
        }
        ObjectNode input = mapper.createObjectNode();
        input.put("meal_type", mealType).put("meal_time", mealTime.toString());
        var items = input.putArray("items");
        for (String entry : entries) {
            ObjectNode item = parseItem(entry, mapper);
            if (item == null) {
                return ask(mapper, null, "请用克数记录每项食物，例如「燕麦 100 克、牛奶 200 克」。");
            }
            items.add(item);
        }
        return prepareWrite(input, mapper);
    }

    private static ObjectNode parseItem(String entry, ObjectMapper mapper) {
        String name = entry;
        String unit = "g";
        BigDecimal amount = null;
        var portion = PORTION.matcher(entry);
        var grams = GRAMS.matcher(entry);
        if (portion.find() && (portion.start() == 0 || portion.end() == entry.length())) {
            amount = portionAmount(portion.group(1));
            unit = NutritionUnitNormalizer.normalize(portion.group(2));
            name =
                    portion.start() == 0
                            ? entry.substring(portion.end())
                            : entry.substring(0, portion.start());
        } else if (grams.find() && (grams.start() == 0 || grams.end() == entry.length())) {
            amount = new BigDecimal(grams.group(1));
            name =
                    grams.start() == 0
                            ? entry.substring(grams.end())
                            : entry.substring(0, grams.start());
        }
        if (!FOOD.matcher(name).matches() || INVALID_FOOD.matcher(name).matches()) {
            return null;
        }
        ObjectNode item = mapper.createObjectNode().put("name", name).put("unit", unit);
        if (amount != null && amount.signum() > 0) {
            item.put("amount", amount);
        } else {
            item.put("unit", "g");
        }
        return item;
    }

    private static BigDecimal portionAmount(String value) {
        if ("半".equals(value)) {
            return new BigDecimal("0.5");
        }
        String numeral = "两".equals(value) ? "二" : value;
        int index = CHINESE_AMOUNTS.indexOf(numeral);
        return numeral.length() == 1 && index >= 0
                ? BigDecimal.valueOf(index + 1)
                : new BigDecimal(numeral);
    }

    private static MealChatRequest applyAmount(
            String previous, BigDecimal grams, ObjectMapper mapper) {
        if (previous == null) {
            return askForMeal(mapper);
        }
        try {
            if (!(mapper.readTree(previous) instanceof ObjectNode draft)
                    || !draft.path("items").isArray()
                    || draft.path("items").isEmpty()) {
                return askForMeal(mapper);
            }
            boolean recommendDinner = draft.path("recommend_dinner").asBoolean(false);
            int target = draft.path("daily_target_kcal").asInt();
            draft.retain("meal_type", "meal_time", "notes", "items");
            MealChatRequest updated = updateAmount(draft, grams, mapper);
            if (recommendDinner && updated.writer() instanceof ObjectNode writer) {
                writer.put("recommend_dinner", true);
                if (target > 0) writer.put("daily_target_kcal", target);
                var date =
                        Instant.parse(draft.path("meal_time").asText()).atZone(ZONE).toLocalDate();
                return new MealChatRequest(writer, date);
            }
            return updated;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法读取上一轮饮食草稿", exception);
        }
    }

    private static MealChatRequest updateAmount(
            ObjectNode draft, BigDecimal grams, ObjectMapper mapper) {
        JsonNode items = draft.path("items");
        for (JsonNode item : items) {
            if (!(item instanceof ObjectNode) || !item.hasNonNull("name")) {
                return askForMeal(mapper);
            }
        }
        ObjectNode target = null;
        for (JsonNode item : items) {
            if (!item.hasNonNull("amount")) {
                target = (ObjectNode) item;
                break;
            }
        }
        if (target == null && items.size() == 1) {
            target = (ObjectNode) items.get(0);
        }
        if (target == null) {
            return ask(mapper, draft, "请重新发送整餐食物和各自的份量。");
        }
        if (grams.signum() <= 0) {
            return ask(mapper, draft, target.path("name").asText() + "吃了多少克？");
        }
        target.put("amount", grams).put("unit", "g");
        return prepareWrite(draft, mapper);
    }

    private static MealChatRequest prepareWrite(ObjectNode input, ObjectMapper mapper) {
        for (JsonNode item : input.path("items")) {
            if (!item.hasNonNull("amount")) {
                return ask(mapper, input, item.path("name").asText() + "吃了多少克？");
            }
        }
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
