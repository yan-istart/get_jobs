package com.getjobs.worker.utils;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/** 按需求验证机会均分、末页退出与中途停止，不使用浏览器替身。 */
class KeywordRoundRobinTest {
    /** 任一关键词进入下一页之前，其余关键词均获得本轮机会。 */
    @Test
    void everyKeywordGetsOnePageBeforeAnyKeywordGetsItsSecondPage() {
        List<String> visits = new ArrayList<>();
        KeywordRoundRobin.run(List.of("A", "B", "C"), 3, () -> false, (key, page) -> {
            visits.add(key + page);
            return true;
        });
        assertEquals(List.of("A1", "B1", "C1", "A2", "B2", "C2", "A3", "B3", "C3"), visits);
    }

    /** 无更多结果的关键词不再占用轮次，其余关键词继续。 */
    @Test
    void exhaustedKeywordDropsOutWhileOthersContinue() {
        List<String> visits = new ArrayList<>();
        KeywordRoundRobin.run(List.of("A", "B", "C"), 3, () -> false, (key, page) -> {
            visits.add(key + page);
            return key.equals("B") || key.equals("C") && page < 2;
        });
        assertEquals(List.of("A1", "B1", "C1", "B2", "C2", "B3"), visits);
    }

    /** 页内触发日限额或取消后，不再调度下一个关键词。 */
    @Test
    void stopOrLimitDuringPagePreventsAnyFurtherDelivery() {
        AtomicBoolean stop = new AtomicBoolean();
        List<String> visits = new ArrayList<>();
        KeywordRoundRobin.run(List.of("A", "B", "C"), 50, stop::get, (key, page) -> {
            visits.add(key + page);
            stop.set(true);
            return true;
        });
        assertEquals(List.of("A1"), visits);
    }

    /** 提前取消时不触发投递回调，空配置同样没有副作用。 */
    @Test
    void alreadyStoppedOrEmptyQueriesNeverCallDelivery() {
        KeywordRoundRobin.run(List.of("A"), 50, () -> true, (key, page) -> { fail("已经取消"); return true; });
        KeywordRoundRobin.run(List.of(), 50, () -> false, (key, page) -> { fail("空配置"); return true; });
    }

    /** 去重和空白清理避免重复关键词获得额外配额。 */
    @Test
    void emptyAndDuplicateKeywordsDoNotReceiveExtraTurns() {
        var keys = KeywordRoundRobin.keywords(Arrays.asList(null, " ", " A ", "B", "A", " B "));
        List<String> visits = new ArrayList<>();
        KeywordRoundRobin.run(keys, 1, () -> false, (key, page) -> { visits.add(key + page); return true; });
        assertEquals(List.of("A1", "B1"), visits);
        assertEquals(List.of(), KeywordRoundRobin.keywords(null));
    }

    /** 页数上限无效时显式拒绝。 */
    @Test
    void invalidPageLimitIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> KeywordRoundRobin.run(List.of("A"), 0, () -> false, (key, page) -> true));
    }
}
