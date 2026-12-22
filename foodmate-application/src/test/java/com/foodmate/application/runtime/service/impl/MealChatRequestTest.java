package com.foodmate.application.runtime.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    void choosesReadOnlyQueryOverPreviousMealAndUsesShanghaiDay() {
        var query = MealChatRequest.parse("今天一共摄入多少热量？", "{}", now, mapper);
        assertNull(query.writer());
        assertEquals("2026-12-23", query.calorieDate().toString());
    }
}
