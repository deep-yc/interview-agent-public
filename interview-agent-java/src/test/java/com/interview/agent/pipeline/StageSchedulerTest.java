package com.interview.agent.pipeline;

import com.interview.agent.model.PlannedQuestion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StageScheduler} 与 {@link QuestionPool} 的行为测试。
 * <p>
 * 这两个类是面试「阶段化取题 + 阶段内难度调节」的全部纯逻辑（不依赖 Spring、不碰 LLM），
 * 也是唯一能不起容器就验证难度曲线的地方。测试里统一用一个可配置的假 adjust 函数，
 * 避免把 {@code QuestionPlanner.adjustDifficulty} 的具体阈值耦合进来。
 */
class StageSchedulerTest {

    // ------------------------------------------------------------------
    // 测试用构造工具
    // ------------------------------------------------------------------

    private static PlannedQuestion q(String id, String type, String difficulty) {
        return PlannedQuestion.builder()
                .id(id)
                .content("题目 " + id)
                .type(type)
                .difficulty(difficulty)
                .build();
    }

    /** 造 n 道同类型、同难度的题，id 依次为 idPrefix1..n。 */
    private static List<PlannedQuestion> many(String idPrefix, String type, String difficulty, int n) {
        List<PlannedQuestion> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            list.add(q(idPrefix + i, type, difficulty));
        }
        return list;
    }

    /** 连对 2 题升一档、连错 2 题降一档的简化实现，与 QuestionPlanner 的语义对齐。 */
    private static final StageScheduler.AdjustFunc SIMPLE_ADJUST = (cur, right, wrong) -> {
        if (right >= 2) {
            return switch (cur) {
                case "easy" -> "medium";
                case "medium" -> "hard";
                default -> "hard";
            };
        }
        if (wrong >= 2) {
            return switch (cur) {
                case "hard" -> "medium";
                case "medium" -> "easy";
                default -> "easy";
            };
        }
        return cur;
    };

    /** 记录每次被调用的参数，便于断言「难度是否按预期被推进」。 */
    private static class RecordingAdjust implements StageScheduler.AdjustFunc {
        final List<String> calls = new ArrayList<>();

        @Override
        public String adjust(String current, int consecRight, int consecWrong) {
            calls.add(current + "|r" + consecRight + "|w" + consecWrong);
            return SIMPLE_ADJUST.adjust(current, consecRight, consecWrong);
        }
    }

    /** 把整个面试流程抽干，返回按顺序抽到的「题型/难度/题号」三元组。 */
    private static List<String> drain(StageScheduler sched) {
        List<String> out = new ArrayList<>();
        StageScheduler.Picked p;
        while ((p = sched.next()) != null) {
            out.add(p.question().getType() + "/" + p.difficulty() + "/" + p.question().getId());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 阶段推进
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("阶段推进")
    class StageProgression {

        @Test
        @DisplayName("按 basic → experience → design 顺序提问，每阶段不超过 askNum")
        void asksInStageOrderWithinQuota() {
            List<PlannedQuestion> questions = new ArrayList<>();
            questions.addAll(many("b", "basic", "medium", 10));   // 配额 8
            questions.addAll(many("e", "experience", "medium", 7)); // 配额 5
            questions.addAll(many("d", "design", "medium", 5));    // 配额 2

            StageScheduler sched = new StageScheduler(StageScheduler.DEFAULT_STAGES, questions, SIMPLE_ADJUST);
            List<String> picked = drain(sched);

            assertEquals(8 + 5 + 2, picked.size(), "总题数应等于各阶段配额之和");
            assertEquals(8, picked.subList(0, 8).stream().filter(s -> s.startsWith("basic/")).count());
            assertEquals(5, picked.subList(8, 13).stream().filter(s -> s.startsWith("experience/")).count());
            assertEquals(2, picked.subList(13, 15).stream().filter(s -> s.startsWith("design/")).count());
        }

        @Test
        @DisplayName("totalToAsk 与实际抽出的题数一致")
        void totalToAskMatchesActual() {
            List<PlannedQuestion> questions = new ArrayList<>();
            questions.addAll(many("b", "basic", "medium", 3));
            questions.addAll(many("e", "experience", "medium", 7));
            // design 一个都没有

            StageScheduler sched = new StageScheduler(StageScheduler.DEFAULT_STAGES, questions, SIMPLE_ADJUST);
            int expected = sched.totalToAsk();
            int actual = drain(sched).size();

            assertEquals(3 + 5, expected, "basic 取 min(3,8)=3，experience 取 min(7,5)=5，design 取 0");
            assertEquals(expected, actual);
        }

        @Test
        @DisplayName("没有候选题的阶段被跳过")
        void skipsEmptyStage() {
            List<PlannedQuestion> questions = new ArrayList<>();
            questions.addAll(many("b", "basic", "medium", 2));
            // experience 为空
            questions.addAll(many("d", "design", "medium", 2));

            StageScheduler sched = new StageScheduler(StageScheduler.DEFAULT_STAGES, questions, SIMPLE_ADJUST);
            List<String> picked = drain(sched);

            assertEquals(4, picked.size());
            assertTrue(picked.get(0).startsWith("basic/"));
            assertTrue(picked.get(2).startsWith("design/"), "experience 被跳过后应直接进入 design");
        }

        @Test
        @DisplayName("题目用完后 next() 返回 null，可重复调用")
        void returnsNullWhenExhausted() {
            StageScheduler sched = new StageScheduler(StageScheduler.DEFAULT_STAGES,
                    many("b", "basic", "medium", 1), SIMPLE_ADJUST);

            assertNotNull(sched.next());
            assertNull(sched.next());
            assertNull(sched.next(), "耗尽后再调用仍应返回 null，而不是抛异常");
        }

        @Test
        @DisplayName("完全空题目列表时 totalToAsk=0 且立即返回 null")
        void emptyQuestionList() {
            StageScheduler sched = new StageScheduler(StageScheduler.DEFAULT_STAGES, List.of(), SIMPLE_ADJUST);
            assertEquals(0, sched.totalToAsk());
            assertNull(sched.next());
        }

        @Test
        @DisplayName("题型不在 basic/experience/design 内的题永远不会被抽出")
        void unknownTypeQuestionsAreNeverAsked() {
            List<PlannedQuestion> questions = new ArrayList<>();
            questions.add(q("x1", "coding", "medium"));
            questions.add(q("x2", null, "medium"));
            questions.addAll(many("b", "basic", "medium", 1));

            StageScheduler sched = new StageScheduler(StageScheduler.DEFAULT_STAGES, questions, SIMPLE_ADJUST);
            List<String> picked = drain(sched);

            // byType 按题型分组，coding / null 两类都匹配不到任何 StageConfig，因此只有 basic 那道被问
            assertEquals(1, picked.size());
            assertTrue(picked.get(0).startsWith("basic/"));
            assertTrue(picked.get(0).endsWith("/b1"));
        }
    }

    // ------------------------------------------------------------------
    // 难度调节
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("阶段内难度调节")
    class DifficultyWithinStage {

        @Test
        @DisplayName("初始难度是 medium")
        void startsAtMedium() {
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 5)),
                    many("b", "basic", "medium", 5), SIMPLE_ADJUST);

            assertEquals("medium", sched.next().difficulty());
        }

        @Test
        @DisplayName("连对 2 题升一档：medium → hard")
        void upgradesAfterTwoCorrect() {
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 10)),
                    many("b", "basic", "medium", 10), SIMPLE_ADJUST);

            assertEquals("medium", sched.next().difficulty());
            sched.record(90);                       // 1 连对
            assertEquals("medium", sched.next().difficulty(), "只对 1 题不升档");
            sched.record(85);                       // 2 连对 → hard
            assertEquals("hard", sched.next().difficulty());
        }

        @Test
        @DisplayName("连错 2 题降一档：medium → easy")
        void downgradesAfterTwoWrong() {
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 10)),
                    many("b", "basic", "medium", 10), SIMPLE_ADJUST);

            sched.next();
            sched.record(30);
            assertEquals("medium", sched.next().difficulty(), "只错 1 题不降档");
            sched.record(20);
            assertEquals("easy", sched.next().difficulty());
        }

        @Test
        @DisplayName("70 分是「答得好」的分界")
        void scoreBoundaryAt70() {
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 5)),
                    many("b", "basic", "medium", 5), SIMPLE_ADJUST);

            sched.next();
            sched.record(70);   // 恰好 70 计为答对
            sched.record(70);
            assertEquals("hard", sched.next().difficulty(), "70 分应计入连对");

            assertEquals(0, sched.getConsecWrong());
            assertTrue(sched.getConsecRight() >= 2);
        }

        @Test
        @DisplayName("switch：答对后答错，连对计数清零")
        void correctThenWrongResetsRightCounter() {
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 5)),
                    many("b", "basic", "medium", 5), SIMPLE_ADJUST);

            sched.record(90);
            assertEquals(1, sched.getConsecRight());
            sched.record(40);
            assertEquals(0, sched.getConsecRight());
            assertEquals(1, sched.getConsecWrong());
        }

        @Test
        @DisplayName("每答一题都会调用一次 adjust，参数是「换档前的难度 + 累加后的计数」")
        void adjustIsCalledWithCurrentState() {
            RecordingAdjust rec = new RecordingAdjust();
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 5)),
                    many("b", "basic", "medium", 5), rec);

            sched.next();
            sched.record(90);
            sched.record(90);

            // record() 先累加计数再调 adjust，所以 r1、r2 是预期值
            assertEquals(List.of("medium|r1|w0", "medium|r2|w0"), rec.calls);
        }

        @Test
        @DisplayName("当前实现：换档后不重置连对/连错计数（hard 连错 3 题会连降两档）")
        void countersAreNotResetAfterDifficultyChange() {
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 10)),
                    many("b", "basic", "medium", 10), SIMPLE_ADJUST);

            sched.next();
            sched.record(30);                       // w1，仍 medium
            sched.record(30);                       // w2 → easy
            sched.record(30);                       // w3，仍然 >=2 → 继续降到 easy（已是下限）
            assertEquals("easy", sched.next().difficulty());
            assertEquals(3, sched.getConsecWrong(), "计数没有在换档时清零，这是当前实现的已知行为");
        }
    }

    // ------------------------------------------------------------------
    // 阶段切换
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("阶段切换")
    class StageSwitch {

        @Test
        @DisplayName("进入新阶段时难度重置为 medium、连对连错清零")
        void resetsDifficultyOnNewStage() {
            List<PlannedQuestion> questions = new ArrayList<>();
            questions.addAll(many("b", "basic", "medium", 2));
            questions.addAll(many("e", "experience", "medium", 2));

            // 每阶段配额设成 1，方便第二题就切到 experience 阶段
            List<StageScheduler.StageConfig> stages = List.of(
                    new StageScheduler.StageConfig("basic", 1),
                    new StageScheduler.StageConfig("experience", 1));

            StageScheduler sched = new StageScheduler(stages, questions, SIMPLE_ADJUST);

            StageScheduler.Picked first = sched.next();
            assertEquals("basic", first.question().getType());
            sched.record(95);
            sched.record(95);                       // basic 阶段内连对 2 题
            assertEquals(2, sched.getConsecRight());

            StageScheduler.Picked second = sched.next();
            assertEquals("experience", second.question().getType());
            assertEquals("medium", second.difficulty(), "新阶段难度必须重置为 medium");
            assertEquals(0, sched.getConsecRight(), "新阶段连对计数清零");
            assertEquals(0, sched.getConsecWrong());
        }
    }

    // ------------------------------------------------------------------
    // QuestionPool 的取题与回退
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("QuestionPool 难度分桶")
    class PoolBehavior {

        @Test
        @DisplayName("优先从目标难度桶取题")
        void prefersTargetBucket() {
            QuestionPool pool = new QuestionPool(List.of(
                    q("e1", "basic", "easy"),
                    q("m1", "basic", "medium"),
                    q("h1", "basic", "hard")));

            assertEquals("e1", pool.next("easy").getId());
            assertEquals("m1", pool.next("medium").getId());
            assertEquals("h1", pool.next("hard").getId());
            assertTrue(pool.isEmpty());
        }

        @Test
        @DisplayName("目标桶为空时按 easy→medium→hard 就近回退")
        void fallsBackWhenTargetBucketEmpty() {
            QuestionPool pool = new QuestionPool(List.of(q("h1", "basic", "hard")));
            assertEquals("h1", pool.next("easy").getId(), "没有 easy/medium 时应回退到 hard");
        }

        @Test
        @DisplayName("难度为 null 或非法值时归入 medium 桶")
        void unknownDifficultyGoesToMedium() {
            QuestionPool pool = new QuestionPool(List.of(
                    q("n1", "basic", null),
                    q("n2", "basic", "impossible")));

            assertEquals("n1", pool.next("medium").getId());
            assertEquals("n2", pool.next("medium").getId());
        }

        @Test
        @DisplayName("target 为 null 不抛 NPE（回归：Map.of 的 getOrDefault 对 null key 会炸）")
        void nullTargetDoesNotThrow() {
            QuestionPool pool = new QuestionPool(List.of(q("m1", "basic", "medium")));
            PlannedQuestion picked = pool.next(null);
            assertNotNull(picked);
            assertEquals("m1", picked.getId());
        }

        @Test
        @DisplayName("取空后返回 null")
        void returnsNullWhenPoolEmpty() {
            QuestionPool pool = new QuestionPool(List.of(q("m1", "basic", "medium")));
            assertNotNull(pool.next("medium"));
            assertNull(pool.next("medium"));
        }

        @Test
        @DisplayName("同一个题池实例只消费一次，不重复出题")
        void doesNotRepeatQuestions() {
            QuestionPool pool = new QuestionPool(List.of(
                    q("m1", "basic", "medium"),
                    q("m2", "basic", "medium")));

            PlannedQuestion first = pool.next("medium");
            PlannedQuestion second = pool.next("medium");
            assertNotNull(first);
            assertNotNull(second);
            assertTrue(!first.getId().equals(second.getId()));
            assertNull(pool.next("medium"));
        }
    }

    // ------------------------------------------------------------------
    // 其余边界
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("Picked 记录")
    class PickedRecord {

        @Test
        @DisplayName("Picked 里带着被抽中的题目对象本身")
        void pickedCarriesQuestionReference() {
            PlannedQuestion only = q("b1", "basic", "medium");
            StageScheduler sched = new StageScheduler(
                    List.of(new StageScheduler.StageConfig("basic", 1)), List.of(only), SIMPLE_ADJUST);

            StageScheduler.Picked p = sched.next();
            assertSame(only, p.question());
            assertEquals("medium", p.difficulty());
        }
    }
}
