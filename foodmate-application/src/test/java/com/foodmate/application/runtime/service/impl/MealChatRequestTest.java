package com.foodmate.application.runtime.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class MealChatRequestTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Instant now = Instant.parse("2026-12-22T16:01:00Z");

    @Test
    void bindsAmountOnlyToPendingMealAndKeepsOriginalTime() {
        var draft = MealChatRequest.parse("帮我记一下，早餐吃了燕麦", null, now, mapper).writer();
        assertTrue(draft.has("clarification_question"));
        var input =
                MealChatRequest.parse(
                                "100 克",
                                draft.path("details").toString(),
                                now.plusSeconds(5),
                                mapper)
                        .writer()
                        .path("input");
        assertEquals("breakfast", input.path("meal_type").asText());
        assertEquals("燕麦", input.at("/items/0/name").asText());
        assertEquals(100, input.at("/items/0/amount").asInt());
        var edited =
                MealChatRequest.parse("其实是80克", input.toString(), now.plusSeconds(10), mapper)
                        .writer()
                        .path("input");
        assertEquals(80, edited.at("/items/0/amount").asInt());
        assertEquals(now.toString(), edited.path("meal_time").asText());
        assertTrue(
                MealChatRequest.parse("100克", null, now, mapper)
                        .writer()
                        .has("clarification_question"));
        assertNull(MealChatRequest.parse("燕麦怎么做", null, now, mapper).writer());
    }

    @Test
    void keepsTheCombinationWhenUserSuppliesMissingAmount() {
        var first = MealChatRequest.parse("记录早餐吃了燕麦，再查询今天摄入，再推荐晚餐", null, now, mapper);
        assertTrue(first.writer().path("recommend_dinner").asBoolean());
        var draft = (com.fasterxml.jackson.databind.node.ObjectNode) first.writer().path("details");
        draft.put("recommend_dinner", true);
        var followUp =
                MealChatRequest.parse("100 克", draft.toString(), now.plusSeconds(86400), mapper);
        assertTrue(followUp.writer().path("recommend_dinner").asBoolean());
        assertEquals(first.calorieDate(), followUp.calorieDate());
        assertEquals(100, followUp.writer().at("/input/items/0/amount").asInt());
    }

    @Test
    void keepsExplicitGramAmountsForMultipleFoods() {
        var input =
                MealChatRequest.parse("午餐吃了200克米饭、鸡胸肉150g和西兰花80克。", null, now, mapper)
                        .writer()
                        .path("input");
        assertEquals("lunch", input.path("meal_type").asText());
        assertEquals(3, input.path("items").size());
        assertEquals("米饭", input.at("/items/0/name").asText());
        assertEquals(200, input.at("/items/0/amount").asInt());
        assertEquals("鸡胸肉", input.at("/items/1/name").asText());
        assertEquals(150, input.at("/items/1/amount").asInt());
        assertEquals(80, input.at("/items/2/amount").asInt());
    }

    @Test
    void asksForMissingFoodAmountsInOrderAndPreservesTheMealTime() {
        var breakfast = MealChatRequest.parse("早餐吃了燕麦、牛奶和草莓50克", null, now, mapper).writer();
        assertEquals("燕麦吃了多少克？", breakfast.path("clarification_question").asText());
        var second =
                MealChatRequest.parse(
                                "80克",
                                breakfast.path("details").toString(),
                                now.plusSeconds(2),
                                mapper)
                        .writer();
        assertEquals("牛奶吃了多少克？", second.path("clarification_question").asText());
        assertEquals(80, second.at("/details/items/0/amount").asInt());

        var complete =
                MealChatRequest.parse(
                                "120克",
                                second.path("details").toString(),
                                now.plusSeconds(4),
                                mapper)
                        .writer()
                        .path("input");
        assertEquals(now.toString(), complete.path("meal_time").asText());
        assertEquals(80, complete.at("/items/0/amount").asInt());
        assertEquals(120, complete.at("/items/1/amount").asInt());
        assertEquals(50, complete.at("/items/2/amount").asInt());
        assertTrue(
                MealChatRequest.parse("改成100克", complete.toString(), now, mapper)
                        .writer()
                        .has("clarification_question"));
    }

    @Test
    void requestsExplicitGramsInsteadOfSavingAnUnsupportedServing() {
        var result = MealChatRequest.parse("早餐吃了燕麦100克和一碗米饭", null, now, mapper).writer();
        assertTrue(result.has("clarification_question"));
        assertFalse(result.has("input"));
    }

    @Test
    void parsesCommonPortionsAndUsesGramsWhenReplacingAnUnknownConversion() {
        var input =
                MealChatRequest.parse("早餐吃了两个鸡蛋和牛奶半杯、豆浆150毫升", null, now, mapper)
                        .writer()
                        .path("input");
        assertEquals("piece", input.at("/items/0/unit").asText());
        assertEquals(2, input.at("/items/0/amount").asInt());
        assertEquals("cup", input.at("/items/1/unit").asText());
        assertEquals(0.5, input.at("/items/1/amount").asDouble());
        assertEquals("milliliter", input.at("/items/2/unit").asText());
        var draft = (ObjectNode) input.deepCopy();
        ((ObjectNode) draft.at("/items/1")).remove("amount");
        var filled =
                MealChatRequest.parse("120克", draft.toString(), now, mapper).writer().path("input");
        assertEquals("piece", filled.at("/items/0/unit").asText());
        assertEquals("g", filled.at("/items/1/unit").asText());
        assertEquals(120, filled.at("/items/1/amount").asInt());
    }

    @Test
    void choosesReadOnlyQueryOverPreviousMealAndUsesShanghaiDay() {
        var query = MealChatRequest.parse("今天一共摄入多少热量？", "{}", now, mapper);
        assertNull(query.writer());
        assertEquals("2026-12-23", query.calorieDate().toString());
    }
}
