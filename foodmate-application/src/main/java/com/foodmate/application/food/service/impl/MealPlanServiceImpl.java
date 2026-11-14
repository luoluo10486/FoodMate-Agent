package com.foodmate.application.food.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.foodmate.application.common.service.OperationAuditService;
import com.foodmate.application.food.port.out.MealPlanRepository;
import com.foodmate.application.food.service.MealPlanService;
import com.foodmate.shared.error.BusinessException;
import com.foodmate.shared.error.ErrorCode;
import com.foodmate.shared.id.IdGenerator;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 餐食计划应用服务；计划内容可以来自模型，但状态和校验由 Java 决定。 */
@Service
@Profile({"local", "prod"})
public class MealPlanServiceImpl implements MealPlanService {
    private static final Set<String> REQUIRED_MEALS = Set.of("breakfast", "lunch", "dinner");
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private final MealPlanRepository store;
    private final IdGenerator ids;
    private final ObjectMapper mapper;
    private final OperationAuditService audit;

    @org.springframework.beans.factory.annotation.Autowired
    public MealPlanServiceImpl(
            MealPlanRepository store,
            IdGenerator ids,
            ObjectMapper mapper,
            OperationAuditService audit) {
        this.store = store;
        this.ids = ids;
        this.mapper = mapper.copy().findAndRegisterModules();
        this.audit = Objects.requireNonNull(audit, "OperationAuditService is required");
    }

    @Override
    @Transactional
    public PlanView create(long userId, CreateCommand command) {
        String key = command == null ? null : command.idempotencyKey();
        String digest = null;
        String targetId = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            validateInput(userId, command);
            key = optionalIdempotencyKey(command.idempotencyKey());
            digest = digest("create", command);
            long id = ids.nextId();
            targetId = Long.toString(id);
            if (key != null) {
                MealPlanRepository.IdempotencyRecord previous = store.findIdempotency(userId, key);
                if (previous != null) return replayOrConflict(userId, key, digest);
                reserveAudit(userId, key, digest, "meal_plan.create", id, attempt);
            }
            JsonNode constraints = constraints(command);
            JsonNode validation = validation(command);
            if (store.insertPlan(
                            new MealPlanRepository.PlanWrite(
                                    id,
                                    userId,
                                    command.sessionId(),
                                    command.planName(),
                                    command.days(),
                                    command.budget(),
                                    json(constraints),
                                    json(command.daysPlan()),
                                    json(validation),
                                    "draft",
                                    key,
                                    1))
                    != 1) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR, "餐食计划写入失败");
            }
            synchronizeMealSlots(userId, id, 1, command.daysPlan());
            PlanView result =
                    view(key == null ? requirePlan(userId, id) : requirePlan(userId, id, false));
            if (key != null) completeAudit(userId, key, auditSummary(result));
            return result;
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId, targetId, "meal_plan.create", key, digest, attempt, exception);
            throw exception;
        }
    }

    @Override
    @Transactional
    public PlanView get(long userId, long mealPlanId) {
        MealPlanRepository.PlanSnapshot plan = requirePlan(userId, mealPlanId, false);
        ensureMealSlots(plan);
        return view(plan);
    }

    @Override
    @Transactional
    public List<PlanView> list(long userId) {
        return store.findOwnedPlans(userId, true).stream()
                .map(
                        plan -> {
                            ensureMealSlots(plan);
                            return view(plan);
                        })
                .toList();
    }

    @Override
    @Transactional
    public PlanView update(long userId, long mealPlanId, long revision, UpdateCommand command) {
        String key = command == null ? null : command.idempotencyKey();
        String digest = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            validateUpdate(command);
            key = requireIdempotencyKey(command.idempotencyKey());
            digest = digest("update", mealPlanId, revision, command);
            MealPlanRepository.IdempotencyRecord previous = store.findIdempotency(userId, key);
            if (previous != null) return replayOrConflict(userId, key, digest);
            MealPlanRepository.PlanSnapshot current = requirePlan(userId, mealPlanId, false);
            requireRevision(current, revision);
            reserveAudit(userId, key, digest, "meal_plan.update", mealPlanId, attempt);
            JsonNode constraints = constraints(command);
            JsonNode validation = validation(command);
            if (store.updatePlan(
                            new MealPlanRepository.UpdatePlanWrite(
                                    userId,
                                    mealPlanId,
                                    revision,
                                    command.planName(),
                                    command.days(),
                                    command.budget(),
                                    json(constraints),
                                    json(command.daysPlan()),
                                    json(validation)))
                    != 1) {
                throw new BusinessException(ErrorCode.CONFLICT, "餐食计划版本已变化");
            }
            long nextRevision = revision + 1;
            synchronizeMealSlots(userId, mealPlanId, nextRevision, command.daysPlan());
            if (!refreshShoppingList(userId, mealPlanId, command.daysPlan()))
                store.softDeleteShoppingList(userId, mealPlanId);
            PlanView result = view(requirePlan(userId, mealPlanId, false));
            completeAudit(userId, key, auditSummary(result));
            return result;
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId,
                    Long.toString(mealPlanId),
                    "meal_plan.update",
                    key,
                    digest,
                    attempt,
                    exception);
            throw exception;
        }
    }

    @Override
    @Transactional
    public PlanView validate(long userId, long mealPlanId) {
        return validateInternal(userId, mealPlanId, null, null, true);
    }

    @Override
    @Transactional
    public PlanView validate(long userId, long mealPlanId, String idempotencyKey) {
        return validateInternal(
                userId, mealPlanId, null, requireIdempotencyKey(idempotencyKey), false);
    }

    @Override
    @Transactional
    public PlanView validate(long userId, long mealPlanId, long revision, String idempotencyKey) {
        return validateInternal(
                userId, mealPlanId, revision, requireIdempotencyKey(idempotencyKey), false);
    }

    private PlanView validateInternal(
            long userId,
            long mealPlanId,
            Long expectedRevision,
            String idempotencyKey,
            boolean legacyRepositoryPath) {
        String digest = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            MealPlanRepository.PlanSnapshot plan =
                    legacyRepositoryPath
                            ? requirePlan(userId, mealPlanId)
                            : requirePlan(userId, mealPlanId, false);
            long revision = expectedRevision == null ? plan.revision() : expectedRevision;
            if (expectedRevision != null) requireRevision(plan, expectedRevision);
            digest = digest("validate", mealPlanId, revision);
            if (idempotencyKey != null) {
                MealPlanRepository.IdempotencyRecord previous =
                        store.findIdempotency(userId, idempotencyKey);
                if (previous != null) return replayOrConflict(userId, idempotencyKey, digest);
                reserveAudit(
                        userId, idempotencyKey, digest, "meal_plan.validate", mealPlanId, attempt);
            }
            if (!"draft".equals(plan.status()) && !"validated".equals(plan.status()))
                throw new BusinessException(ErrorCode.CONFLICT, "只有 draft 或 validated 计划可以校验");
            CreateCommand command = command(plan);
            JsonNode validation = validation(command);
            String status = validation.get("valid").asBoolean() ? "validated" : "draft";
            int updated =
                    legacyRepositoryPath
                            ? store.updatePlanStatus(userId, mealPlanId, status, json(validation))
                            : store.updatePlanStatus(
                                    userId, mealPlanId, revision, status, json(validation));
            if (updated != 1) throw new BusinessException(ErrorCode.CONFLICT, "餐食计划状态已变化");
            synchronizeMealSlots(userId, mealPlanId, revision + 1, read(plan.planJson()));
            PlanView result =
                    view(
                            legacyRepositoryPath
                                    ? requirePlan(userId, mealPlanId)
                                    : requirePlan(userId, mealPlanId, false));
            if (idempotencyKey != null) completeAudit(userId, idempotencyKey, auditSummary(result));
            return result;
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId,
                    Long.toString(mealPlanId),
                    "meal_plan.validate",
                    idempotencyKey,
                    digest,
                    attempt,
                    exception);
            throw exception;
        }
    }

    @Override
    @Transactional
    public PlanView save(long userId, long mealPlanId) {
        return saveInternal(userId, mealPlanId, null, null, true);
    }

    @Override
    @Transactional
    public PlanView save(long userId, long mealPlanId, String idempotencyKey) {
        return saveInternal(userId, mealPlanId, null, requireIdempotencyKey(idempotencyKey), false);
    }

    @Override
    @Transactional
    public PlanView save(long userId, long mealPlanId, long revision, String idempotencyKey) {
        return saveInternal(
                userId, mealPlanId, revision, requireIdempotencyKey(idempotencyKey), false);
    }

    private PlanView saveInternal(
            long userId,
            long mealPlanId,
            Long expectedRevision,
            String idempotencyKey,
            boolean legacyRepositoryPath) {
        String digest = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            MealPlanRepository.PlanSnapshot plan =
                    legacyRepositoryPath
                            ? requirePlan(userId, mealPlanId)
                            : requirePlan(userId, mealPlanId, false);
            long revision = expectedRevision == null ? plan.revision() : expectedRevision;
            if (expectedRevision != null) requireRevision(plan, expectedRevision);
            digest = digest("save", mealPlanId, revision);
            if (idempotencyKey != null) {
                MealPlanRepository.IdempotencyRecord previous =
                        store.findIdempotency(userId, idempotencyKey);
                if (previous != null) return replayOrConflict(userId, idempotencyKey, digest);
                reserveAudit(userId, idempotencyKey, digest, "meal_plan.save", mealPlanId, attempt);
            }
            if (!"validated".equals(plan.status()))
                throw new BusinessException(ErrorCode.CONFLICT, "只有 validated 计划可以保存");
            JsonNode validation = read(plan.validationJson());
            if (!validation.path("valid").asBoolean(false))
                throw new BusinessException(ErrorCode.CONFLICT, "餐食计划校验未通过");
            int updated =
                    legacyRepositoryPath
                            ? store.updatePlanStatus(
                                    userId, mealPlanId, "saved", plan.validationJson())
                            : store.updatePlanStatus(
                                    userId, mealPlanId, revision, "saved", plan.validationJson());
            if (updated != 1) throw new BusinessException(ErrorCode.CONFLICT, "餐食计划状态已变化");
            PlanView result =
                    view(
                            legacyRepositoryPath
                                    ? requirePlan(userId, mealPlanId)
                                    : requirePlan(userId, mealPlanId, false));
            if (idempotencyKey != null) completeAudit(userId, idempotencyKey, auditSummary(result));
            return result;
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId,
                    Long.toString(mealPlanId),
                    "meal_plan.save",
                    idempotencyKey,
                    digest,
                    attempt,
                    exception);
            throw exception;
        }
    }

    @Override
    @Transactional
    public ShoppingListView shoppingList(long userId, long mealPlanId) {
        String digest = digest("shopping_list", mealPlanId);
        try {
            MealPlanRepository.PlanSnapshot plan = requirePlan(userId, mealPlanId);
            if (!"saved".equals(plan.status()))
                throw new BusinessException(ErrorCode.CONFLICT, "只有 saved 计划可以生成购物清单");
            MealPlanRepository.ShoppingListSnapshot existing =
                    store.findOwnedShoppingList(userId, mealPlanId);
            MealPlanRepository.ShoppingListSnapshot list;
            if (existing != null) {
                list = existing;
            } else {
                ArrayNode items = aggregateShoppingItems(read(plan.planJson()));
                long id = ids.nextId();
                if (store.insertShoppingList(
                                new MealPlanRepository.ShoppingListWrite(
                                        id, mealPlanId, userId, json(items), "generated"))
                        != 1) throw new BusinessException(ErrorCode.INTERNAL_ERROR, "购物清单写入失败");
                list = store.findOwnedShoppingList(userId, mealPlanId);
            }
            synchronizeShoppingItems(
                    userId, mealPlanId, list, aggregateShoppingItems(read(plan.planJson())));
            ShoppingListView result =
                    shoppingView(
                            list,
                            store.findShoppingItems(userId, mealPlanId, list.shoppingListId()));
            audit.record(
                    userId,
                    "shopping_list",
                    Long.toString(result.shoppingListId()),
                    "meal_plan.shopping_list",
                    "success",
                    null,
                    digest,
                    null,
                    Map.of("meal_plan_id", mealPlanId, "status", result.status()));
            return result;
        } catch (RuntimeException exception) {
            audit.recordFailure(
                    userId,
                    "shopping_list",
                    Long.toString(mealPlanId),
                    "meal_plan.shopping_list",
                    "failed",
                    errorCode(exception),
                    digest,
                    null,
                    Map.of("meal_plan_id", mealPlanId));
            throw exception;
        }
    }

    @Override
    @Transactional
    public ShoppingListView setShoppingItemPurchased(
            long userId,
            long mealPlanId,
            long shoppingListItemId,
            boolean purchased,
            String idempotencyKey) {
        String key = idempotencyKey;
        String digest = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            key = requireIdempotencyKey(idempotencyKey);
            digest = digest("shopping_item", mealPlanId, shoppingListItemId, purchased);
            MealPlanRepository.IdempotencyRecord previous = store.findIdempotency(userId, key);
            if (previous != null) {
                requireSameDigest(previous, digest);
                if ("success".equals(previous.result())) return shoppingList(userId, mealPlanId);
                throw new BusinessException(ErrorCode.CONFLICT, "幂等请求正在处理中");
            }
            MealPlanRepository.PlanSnapshot plan = requirePlan(userId, mealPlanId, false);
            if (!"saved".equals(plan.status()))
                throw new BusinessException(ErrorCode.CONFLICT, "只有 saved 计划可以更新购物项");
            attempt.reservationAttempted = true;
            if (audit.reserve(
                            userId,
                            "shopping_list_item",
                            Long.toString(shoppingListItemId),
                            "meal_plan.shopping_item.purchased",
                            digest,
                            key,
                            Map.of("meal_plan_id", mealPlanId))
                    != 1) throw new BusinessException(ErrorCode.CONFLICT, "幂等请求已被其他请求占用");
            attempt.reserved = true;
            MealPlanRepository.ShoppingListSnapshot list =
                    store.findOwnedShoppingList(userId, mealPlanId);
            if (list == null
                    || store.findShoppingItems(userId, mealPlanId, list.shoppingListId()).stream()
                            .noneMatch(item -> item.shoppingListItemId() == shoppingListItemId))
                throw new BusinessException(ErrorCode.NOT_FOUND, "购物项不存在");
            if (store.updateShoppingItemPurchased(userId, shoppingListItemId, purchased) != 1)
                throw new BusinessException(ErrorCode.CONFLICT, "购物项状态已变化");
            ShoppingListView result = shoppingList(userId, mealPlanId);
            completeAudit(userId, key, shoppingAuditSummary(shoppingListItemId, purchased));
            return result;
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId,
                    Long.toString(shoppingListItemId),
                    "meal_plan.shopping_item.purchased",
                    key,
                    digest,
                    attempt,
                    exception,
                    "shopping_list_item");
            throw exception;
        }
    }

    @Override
    @Transactional
    public ProgressView progress(long userId, long mealPlanId) {
        MealPlanRepository.PlanSnapshot source = requirePlan(userId, mealPlanId, false);
        ensureMealSlots(source);
        PlanView plan = view(source);
        return new ProgressView(
                mealPlanId,
                plan.executableMealCount(),
                plan.completedMealCount(),
                plan.completionRatio(),
                plan.mealSlots());
    }

    @Override
    @Transactional
    public void delete(long userId, long mealPlanId, long revision, String idempotencyKey) {
        String key = idempotencyKey;
        String digest = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            key = requireIdempotencyKey(idempotencyKey);
            digest = digest("delete", mealPlanId, revision);
            MealPlanRepository.IdempotencyRecord previous = store.findIdempotency(userId, key);
            if (previous != null) {
                replayVoidOrConflict(previous, digest);
                return;
            }
            MealPlanRepository.PlanSnapshot current = requirePlan(userId, mealPlanId, false);
            requireRevision(current, revision);
            reserveAudit(userId, key, digest, "meal_plan.delete", mealPlanId, attempt);
            if (store.softDelete(userId, mealPlanId, revision) != 1)
                throw new BusinessException(ErrorCode.CONFLICT, "餐食计划版本已变化");
            store.softDeleteShoppingList(userId, mealPlanId);
            completeAudit(userId, key, "{}");
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId,
                    Long.toString(mealPlanId),
                    "meal_plan.delete",
                    key,
                    digest,
                    attempt,
                    exception);
            throw exception;
        }
    }

    @Override
    @Transactional
    public PlanView restore(long userId, long mealPlanId, long revision, String idempotencyKey) {
        String key = idempotencyKey;
        String digest = null;
        AuditAttempt attempt = new AuditAttempt();
        try {
            key = requireIdempotencyKey(idempotencyKey);
            digest = digest("restore", mealPlanId, revision);
            MealPlanRepository.IdempotencyRecord previous = store.findIdempotency(userId, key);
            if (previous != null) return replayOrConflict(userId, key, digest);
            MealPlanRepository.PlanSnapshot current = store.findOwnedPlan(userId, mealPlanId, true);
            if (current == null || !current.deleted())
                throw new BusinessException(ErrorCode.NOT_FOUND, "餐食计划不存在");
            requireRevision(current, revision);
            reserveAudit(userId, key, digest, "meal_plan.restore", mealPlanId, attempt);
            if (store.restore(userId, mealPlanId, revision) != 1)
                throw new BusinessException(ErrorCode.CONFLICT, "餐食计划版本已变化");
            PlanView result = view(requirePlan(userId, mealPlanId, false));
            completeAudit(userId, key, auditSummary(result));
            return result;
        } catch (RuntimeException exception) {
            recordFailureIfNeeded(
                    userId,
                    Long.toString(mealPlanId),
                    "meal_plan.restore",
                    key,
                    digest,
                    attempt,
                    exception);
            throw exception;
        }
    }

    private void validateInput(long userId, CreateCommand command) {
        if (command == null) throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "计划参数不能为空");
        validateValues(
                userId,
                command.sessionId(),
                command.planName(),
                command.people(),
                command.days(),
                command.budget(),
                command.calorieTarget(),
                command.proteinTarget(),
                command.allergens(),
                command.dislikes());
        optionalIdempotencyKey(command.idempotencyKey());
    }

    private void validateUpdate(UpdateCommand command) {
        if (command == null) throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "计划参数不能为空");
        validateValues(
                0L,
                null,
                command.planName(),
                command.people(),
                command.days(),
                command.budget(),
                command.calorieTarget(),
                command.proteinTarget(),
                command.allergens(),
                command.dislikes());
        requireIdempotencyKey(command.idempotencyKey());
    }

    private void validateValues(
            long userId,
            Long sessionId,
            String planName,
            int people,
            int days,
            BigDecimal budget,
            Integer calorieTarget,
            Integer proteinTarget,
            List<String> allergens,
            List<String> dislikes) {
        if (sessionId != null && userId > 0 && !store.sessionOwned(userId, sessionId))
            throw new BusinessException(ErrorCode.NOT_FOUND, "来源会话不存在");
        if (people < 1 || people > 20)
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "人数必须在 1 到 20 之间");
        if (days < 1 || days > 7)
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "计划天数必须在 1 到 7 天之间");
        if (planName != null && planName.length() > 128)
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "计划名称过长");
        if (budget != null && (budget.signum() < 0 || budget.scale() > 2))
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "预算无效");
        if (calorieTarget != null && calorieTarget < 0)
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "热量目标无效");
        if (proteinTarget != null && proteinTarget < 0)
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "蛋白质目标无效");
        validateStrings(allergens, "过敏原");
        validateStrings(dislikes, "忌口");
    }

    private void validateStrings(List<String> values, String label) {
        if (values == null) return;
        for (String value : values)
            if (value == null || value.isBlank() || value.length() > 128)
                throw new BusinessException(ErrorCode.INVALID_ARGUMENT, label + "无效");
    }

    private JsonNode constraints(CreateCommand command) {
        return constraints(
                command.people(),
                command.calorieTarget(),
                command.proteinTarget(),
                command.allergens(),
                command.dislikes());
    }

    private JsonNode constraints(UpdateCommand command) {
        return constraints(
                command.people(),
                command.calorieTarget(),
                command.proteinTarget(),
                command.allergens(),
                command.dislikes());
    }

    private JsonNode constraints(
            int people,
            Integer calorieTarget,
            Integer proteinTarget,
            List<String> allergens,
            List<String> dislikes) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.put("people", people);
        if (calorieTarget != null) node.put("calorie_target", calorieTarget);
        if (proteinTarget != null) node.put("protein_target", proteinTarget);
        node.set("allergens", mapper.valueToTree(allergens));
        node.set("dislikes", mapper.valueToTree(dislikes));
        return node;
    }

    private JsonNode validation(CreateCommand command) {
        return validation(
                command.days(), command.daysPlan(), command.allergens(), command.dislikes());
    }

    private JsonNode validation(UpdateCommand command) {
        return validation(
                command.days(), command.daysPlan(), command.allergens(), command.dislikes());
    }

    private JsonNode validation(
            int days, JsonNode daysPlan, List<String> allergens, List<String> dislikes) {
        ArrayNode errors = JsonNodeFactory.instance.arrayNode();
        ArrayNode warnings = JsonNodeFactory.instance.arrayNode();
        if (!daysPlan.isArray() || daysPlan.size() != days)
            errors.add("days_plan 必须包含与 days 相同数量的天");
        else {
            for (int index = 0; index < daysPlan.size(); index++) {
                JsonNode day = daysPlan.get(index);
                if (!day.isObject()) {
                    errors.add("第 " + (index + 1) + " 天必须是对象");
                    continue;
                }
                Set<String> meals = new HashSet<>();
                for (String meal : REQUIRED_MEALS) {
                    JsonNode mealNode = day.get(meal);
                    if (mealNode == null || !mealNode.isObject())
                        errors.add("第 " + (index + 1) + " 天缺少 " + meal);
                    else meals.add(meal);
                }
                if (meals.size() < REQUIRED_MEALS.size()) continue;
                String serialized = day.toString().toLowerCase(Locale.ROOT);
                for (String forbidden : allergens)
                    if (serialized.contains(forbidden.toLowerCase(Locale.ROOT)))
                        errors.add("第 " + (index + 1) + " 天包含过敏原: " + forbidden);
                for (String disliked : dislikes)
                    if (serialized.contains(disliked.toLowerCase(Locale.ROOT)))
                        warnings.add("第 " + (index + 1) + " 天包含忌口: " + disliked);
            }
        }
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("valid", errors.isEmpty());
        result.set("errors", errors);
        result.set("issues", errors.deepCopy());
        result.set("warnings", warnings);
        result.set("nutrition_summary", JsonNodeFactory.instance.objectNode());
        result.set("budget_summary", JsonNodeFactory.instance.objectNode());
        result.put("checked_at", Instant.now().toString());
        return result;
    }

    private void synchronizeMealSlots(
            long userId, long mealPlanId, long planRevision, JsonNode planJson) {
        if (planJson == null || !planJson.isArray()) return;
        List<MealPlanRepository.MealSlotSnapshot> existing =
                safeList(store.findMealSlots(userId, mealPlanId));
        List<String> activeKeys = new ArrayList<>();
        List<String> mealTypes = List.of("breakfast", "lunch", "dinner");
        for (int dayIndex = 0; dayIndex < planJson.size(); dayIndex++) {
            int currentDayIndex = dayIndex;
            JsonNode day = planJson.get(dayIndex);
            if (day == null || !day.isObject()) continue;
            for (String mealType : mealTypes) {
                JsonNode meal = day.get(mealType);
                if (meal == null || !meal.isObject()) continue;
                String slotKey = currentDayIndex + ":" + mealType;
                activeKeys.add(slotKey);
                MealPlanRepository.MealSlotSnapshot previous =
                        existing.stream()
                                .filter(
                                        value ->
                                                value.dayIndex() == currentDayIndex
                                                        && value.mealType().equals(mealType))
                                .findFirst()
                                .orElse(null);
                store.upsertMealSlot(
                        new MealPlanRepository.MealSlotWrite(
                                previous == null ? ids.nextId() : previous.mealPlanMealId(),
                                mealPlanId,
                                userId,
                                currentDayIndex,
                                mealType,
                                meal.path("name").asText(null),
                                json(meal),
                                planRevision));
            }
        }
        store.softDeleteMealSlotsNotInKeys(userId, mealPlanId, activeKeys);
    }

    /** 兼容迁移前创建的计划，首次读取时补齐稳定餐次身份。 */
    private void ensureMealSlots(MealPlanRepository.PlanSnapshot plan) {
        if (safeList(store.findMealSlots(plan.userId(), plan.mealPlanId())).isEmpty()
                && hasMealSlots(read(plan.planJson()))) {
            synchronizeMealSlots(
                    plan.userId(), plan.mealPlanId(), plan.revision(), read(plan.planJson()));
        }
    }

    private boolean hasMealSlots(JsonNode planJson) {
        if (planJson == null || !planJson.isArray()) return false;
        for (JsonNode day : planJson) {
            if (day == null || !day.isObject()) continue;
            for (String mealType : REQUIRED_MEALS) {
                if (day.path(mealType).isObject()) return true;
            }
        }
        return false;
    }

    private boolean refreshShoppingList(long userId, long mealPlanId, JsonNode planJson) {
        MealPlanRepository.ShoppingListSnapshot list =
                store.findOwnedShoppingList(userId, mealPlanId);
        if (list == null) return false;
        synchronizeShoppingItems(userId, mealPlanId, list, aggregateShoppingItems(planJson));
        return true;
    }

    private void synchronizeShoppingItems(
            long userId,
            long mealPlanId,
            MealPlanRepository.ShoppingListSnapshot list,
            ArrayNode items) {
        if (list == null) return;
        List<String> activeKeys = new ArrayList<>();
        for (JsonNode item : items) {
            String name = item.path("name").asText("").trim();
            String unit = item.path("unit").asText("g").trim();
            if (name.isBlank()) continue;
            String itemKey = shoppingItemKey(name, unit);
            activeKeys.add(itemKey);
            store.upsertShoppingItem(
                    new MealPlanRepository.ShoppingItemWrite(
                            ids.nextId(),
                            list.shoppingListId(),
                            mealPlanId,
                            userId,
                            itemKey,
                            name,
                            decimal(item.get("amount")),
                            unit));
        }
        store.softDeleteShoppingItemsNotInKeys(userId, list.shoppingListId(), activeKeys);
        List<MealPlanRepository.ShoppingItemSnapshot> current =
                safeList(store.findShoppingItems(userId, mealPlanId, list.shoppingListId()));
        if (!current.isEmpty())
            store.updateShoppingListItems(
                    userId, list.shoppingListId(), json(shoppingItemsJson(current)));
    }

    private static String shoppingItemKey(String name, String unit) {
        return name.trim().toLowerCase(Locale.ROOT) + "|" + unit.trim().toLowerCase(Locale.ROOT);
    }

    private ArrayNode shoppingItemsJson(List<MealPlanRepository.ShoppingItemSnapshot> items) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (MealPlanRepository.ShoppingItemSnapshot item : items) {
            ObjectNode node = result.addObject();
            node.put("shopping_list_item_id", item.shoppingListItemId());
            node.put("item_key", item.itemKey());
            node.put("name", item.itemName());
            if (item.amount() == null) node.putNull("amount");
            else node.put("amount", item.amount());
            node.put("unit", item.unit());
            node.put("purchased", item.purchased());
            if (item.purchasedAt() == null) node.putNull("purchased_at");
            else node.put("purchased_at", item.purchasedAt().toString());
        }
        return result;
    }

    private ArrayNode aggregateShoppingItems(JsonNode plan) {
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        if (!plan.isArray()) return result;
        java.util.Map<String, ObjectNode> merged = new java.util.TreeMap<>();
        for (JsonNode day : plan)
            for (String meal : REQUIRED_MEALS) {
                JsonNode mealNode = day.get(meal);
                JsonNode ingredients = mealNode == null ? null : mealNode.get("ingredients");
                if (ingredients == null || !ingredients.isArray()) continue;
                for (JsonNode ingredient : ingredients) {
                    String name = ingredient.path("name").asText("").trim();
                    String unit = ingredient.path("unit").asText("g").trim();
                    if (name.isBlank()) continue;
                    String key =
                            name.toLowerCase(Locale.ROOT) + "|" + unit.toLowerCase(Locale.ROOT);
                    ObjectNode item =
                            merged.computeIfAbsent(
                                    key, ignored -> JsonNodeFactory.instance.objectNode());
                    item.put("name", name);
                    item.put("unit", unit);
                    BigDecimal amount = decimal(ingredient.get("amount"));
                    BigDecimal total =
                            decimal(item.get("amount"))
                                    .add(amount)
                                    .setScale(3, RoundingMode.HALF_UP);
                    item.put("amount", total);
                }
            }
        merged.values().forEach(result::add);
        return result;
    }

    private CreateCommand command(MealPlanRepository.PlanSnapshot plan) {
        JsonNode constraints = read(plan.constraintsJson());
        return new CreateCommand(
                plan.sessionId(),
                plan.planName(),
                constraints.path("people").asInt(1),
                plan.days(),
                plan.budget(),
                constraints.has("calorie_target")
                        ? constraints.get("calorie_target").asInt()
                        : null,
                constraints.has("protein_target")
                        ? constraints.get("protein_target").asInt()
                        : null,
                strings(constraints.get("allergens")),
                strings(constraints.get("dislikes")),
                read(plan.planJson()));
    }

    private PlanView view(MealPlanRepository.PlanSnapshot plan) {
        JsonNode constraints = read(plan.constraintsJson());
        List<MealPlanRepository.MealSlotSnapshot> slots =
                safeList(store.findMealSlots(plan.userId(), plan.mealPlanId()));
        List<MealSlotView> mealSlots =
                slots.stream()
                        .map(
                                value ->
                                        new MealSlotView(
                                                Long.toString(value.mealPlanMealId()),
                                                value.dayIndex(),
                                                value.mealType(),
                                                value.mealName(),
                                                read(value.mealJson()),
                                                value.foodLogCount(),
                                                value.foodLogCount() > 0))
                        .toList();
        int completed = (int) mealSlots.stream().filter(MealSlotView::completed).count();
        BigDecimal ratio =
                mealSlots.isEmpty()
                        ? BigDecimal.ZERO
                        : BigDecimal.valueOf(completed)
                                .divide(
                                        BigDecimal.valueOf(mealSlots.size()),
                                        4,
                                        RoundingMode.HALF_UP);
        return new PlanView(
                plan.mealPlanId(),
                plan.sessionId(),
                plan.planName(),
                constraints.path("people").asInt(1),
                plan.days(),
                plan.budget(),
                constraints,
                read(plan.planJson()),
                read(plan.validationJson()),
                plan.status(),
                plan.revision(),
                plan.deleted(),
                plan.createdAt(),
                plan.updatedAt(),
                mealSlots,
                mealSlots.size(),
                completed,
                ratio);
    }

    private ShoppingListView shoppingView(
            MealPlanRepository.ShoppingListSnapshot value,
            List<MealPlanRepository.ShoppingItemSnapshot> itemSnapshots) {
        if (value == null) throw new BusinessException(ErrorCode.INTERNAL_ERROR, "购物清单写入后无法读取");
        JsonNode items =
                itemSnapshots == null || itemSnapshots.isEmpty()
                        ? read(value.itemsJson())
                        : shoppingItemsJson(itemSnapshots);
        return new ShoppingListView(
                value.shoppingListId(),
                value.mealPlanId(),
                items,
                value.status(),
                value.createdAt(),
                value.updatedAt());
    }

    private static <T> List<T> safeList(List<T> values) {
        return values == null ? List.of() : values;
    }

    private MealPlanRepository.PlanSnapshot requirePlan(long userId, long mealPlanId) {
        MealPlanRepository.PlanSnapshot value = store.findOwnedPlan(userId, mealPlanId);
        if (value == null) throw new BusinessException(ErrorCode.NOT_FOUND, "餐食计划不存在");
        return value;
    }

    private MealPlanRepository.PlanSnapshot requirePlan(
            long userId, long mealPlanId, boolean includeDeleted) {
        MealPlanRepository.PlanSnapshot value =
                store.findOwnedPlan(userId, mealPlanId, includeDeleted);
        if (value == null) throw new BusinessException(ErrorCode.NOT_FOUND, "餐食计划不存在");
        return value;
    }

    private String optionalIdempotencyKey(String value) {
        if (value == null || value.isBlank()) return null;
        return requireIdempotencyKey(value);
    }

    private String requireIdempotencyKey(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_IDEMPOTENCY_KEY_LENGTH)
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "Idempotency-Key 无效");
        return value;
    }

    private void requireRevision(MealPlanRepository.PlanSnapshot plan, long revision) {
        if (plan.revision() != revision)
            throw new BusinessException(ErrorCode.CONFLICT, "餐食计划版本已变化");
    }

    private void reserveAudit(
            long userId,
            String key,
            String digest,
            String action,
            long mealPlanId,
            AuditAttempt attempt) {
        attempt.reservationAttempted = true;
        if (audit.reserve(
                        userId,
                        "meal_plan",
                        Long.toString(mealPlanId),
                        action,
                        digest,
                        key,
                        Map.of())
                != 1) {
            throw new BusinessException(ErrorCode.CONFLICT, "幂等请求已被其他请求占用");
        }
        attempt.reserved = true;
    }

    private void completeAudit(long userId, String key, String responseJson) {
        audit.complete(userId, key, responseJson);
    }

    private void recordFailureIfNeeded(
            long userId,
            String targetId,
            String action,
            String key,
            String digest,
            AuditAttempt attempt,
            RuntimeException exception) {
        recordFailureIfNeeded(
                userId, targetId, action, key, digest, attempt, exception, "meal_plan");
    }

    private void recordFailureIfNeeded(
            long userId,
            String targetId,
            String action,
            String key,
            String digest,
            AuditAttempt attempt,
            RuntimeException exception,
            String targetType) {
        if (userId <= 0
                || key == null
                || key.isBlank()
                || key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) return;
        if (attempt.reserved) {
            recordFailureAfterRollback(
                    userId, targetId, action, key, digest, exception, targetType);
            return;
        }
        if (attempt.reservationAttempted || store.findIdempotency(userId, key) != null) return;
        audit.recordFailure(
                userId,
                targetType,
                targetId,
                action,
                "failed",
                errorCode(exception),
                digest,
                key,
                Map.of("failure", action));
    }

    private void recordFailureAfterRollback(
            long userId,
            String targetId,
            String action,
            String key,
            String digest,
            RuntimeException exception,
            String targetType) {
        Runnable record =
                () ->
                        audit.recordFailure(
                                userId,
                                targetType,
                                targetId,
                                action,
                                "failed",
                                errorCode(exception),
                                digest,
                                key,
                                Map.of("failure", action));
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            record.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) record.run();
                    }
                });
    }

    private static String errorCode(RuntimeException exception) {
        return exception instanceof BusinessException businessException
                ? businessException.errorCode().code()
                : ErrorCode.INTERNAL_ERROR.code();
    }

    private static final class AuditAttempt {
        private boolean reservationAttempted;
        private boolean reserved;
    }

    private static void requireSameDigest(
            MealPlanRepository.IdempotencyRecord previous, String digest) {
        if (!digest.equals(previous.parametersDigest()))
            throw new BusinessException(ErrorCode.CONFLICT, "幂等键对应的请求参数已变化");
    }

    private PlanView replayOrConflict(long userId, String key, String digest) {
        MealPlanRepository.IdempotencyRecord previous = store.findIdempotency(userId, key);
        if (previous == null) throw new BusinessException(ErrorCode.CONFLICT, "幂等请求正在处理中");
        requireSameDigest(previous, digest);
        if (!"success".equals(previous.result()))
            throw new BusinessException(ErrorCode.CONFLICT, "幂等请求正在处理中");
        return replayResponse(userId, previous.responseJson());
    }

    private void replayVoidOrConflict(
            MealPlanRepository.IdempotencyRecord previous, String digest) {
        requireSameDigest(previous, digest);
        if (!"success".equals(previous.result()))
            throw new BusinessException(ErrorCode.CONFLICT, "幂等请求正在处理中");
    }

    private String digest(Object... values) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            mapper.writeValueAsString(
                                                            java.util.Arrays.asList(values))
                                                    .getBytes(StandardCharsets.UTF_8)));
        } catch (JsonProcessingException | NoSuchAlgorithmException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "计划参数摘要计算失败");
        }
    }

    private String digest(String action, CreateCommand command) {
        return digest(
                action,
                command.sessionId(),
                command.planName(),
                command.people(),
                command.days(),
                command.budget(),
                command.calorieTarget(),
                command.proteinTarget(),
                command.allergens(),
                command.dislikes(),
                command.daysPlan());
    }

    private String digest(String action, long mealPlanId, long revision, UpdateCommand command) {
        return digest(
                action,
                mealPlanId,
                revision,
                command.planName(),
                command.people(),
                command.days(),
                command.budget(),
                command.calorieTarget(),
                command.proteinTarget(),
                command.allergens(),
                command.dislikes(),
                command.daysPlan());
    }

    private String digest(String action, long mealPlanId, long revision) {
        return digest(new Object[] {action, mealPlanId, revision});
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "餐食计划 JSON 序列化失败");
        }
    }

    private String auditSummary(PlanView view) {
        try {
            return mapper.writeValueAsString(
                    java.util.Map.of(
                            "resource_id", view.mealPlanId(),
                            "revision", view.revision(),
                            "status", view.status()));
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "餐食计划审计摘要无效");
        }
    }

    private String shoppingAuditSummary(long shoppingListItemId, boolean purchased) {
        try {
            return mapper.writeValueAsString(
                    Map.of(
                            "resource_id", shoppingListItemId,
                            "purchased", purchased,
                            "status", "active"));
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "购物项审计摘要无效");
        }
    }

    private PlanView replayResponse(long userId, String responseJson) {
        try {
            JsonNode summary = mapper.readTree(responseJson);
            long mealPlanId = summary.path("resource_id").asLong(0);
            if (mealPlanId > 0) return view(requirePlan(userId, mealPlanId, true));
            // Compatibility with pre-M1-6 idempotency records. New records retain only this
            // summary.
            return mapper.treeToValue(summary, PlanView.class);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "已保存的计划结果无效");
        }
    }

    private JsonNode read(String value) {
        try {
            return mapper.readTree(value == null ? "{}" : value);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "餐食计划 JSON 无效");
        }
    }

    private static List<String> strings(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> values = new ArrayList<>();
        node.forEach(
                value -> {
                    if (value.isTextual() && !value.asText().isBlank()) values.add(value.asText());
                });
        return List.copyOf(values);
    }

    private static BigDecimal decimal(JsonNode value) {
        return value != null && value.isNumber() ? value.decimalValue() : BigDecimal.ZERO;
    }
}
