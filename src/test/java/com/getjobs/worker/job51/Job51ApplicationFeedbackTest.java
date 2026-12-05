package com.getjobs.worker.job51;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 明确成功、部分结果及批量拒绝的解析，不把点击或未知文本算成功。 */
class Job51ApplicationFeedbackTest {
    /** 反馈类型决定能否重试或标记身份，数量必须在本次提交范围内。 */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "该职位类型不可批量投递|3|UNSUPPORTED|0",
            "投递成功0个，未投递2个，该职位类型不可批量投递|2|UNSUPPORTED|0",
            "投递成功1个，未投递1个，该职位类型不可批量投递|2|PARTIAL|1",
            "投递成功2个，未投递0个|2|CONFIRMED|2",
            "投递成功|2|UNKNOWN|0",
            "申请成功！|1|CONFIRMED|1",
            "已申请|1|CONFIRMED|1",
            "投递成功，未投递2个|2|UNKNOWN|0",
            "投递成功0个|1|PARTIAL|0",
            "投递成功999999999999999999999个|1|UNKNOWN|0",
            "投递成功-1个|1|UNKNOWN|0",
            "投递成功3个|2|UNKNOWN|0",
            "投递成功1个，未投递2个|2|UNKNOWN|0",
            "投递成功1个，达到上限|2|LIMIT|1",
            "投递成功99个，今日投递太多|2|LIMIT|0",
            "需要到企业招聘平台单独申请|2|EXTERNAL|0",
            "本职位要求能保证申请成功|1|UNKNOWN|0"
    })
    void classifiesOnlyConfirmedResults(String text, int requested, Job51ApplicationFeedback.Kind kind, int count) {
        var actual = Job51ApplicationFeedback.parse(text, requested);
        assertEquals(kind, actual.kind());
        assertEquals(count, actual.successCount());
    }

    /** 空反馈和错误的提交规模不得变为成功。 */
    @Test
    void rejectsInvalidRequestSizeAndKeepsMissingFeedbackUnknown() {
        assertEquals(Job51ApplicationFeedback.Kind.UNKNOWN, Job51ApplicationFeedback.parse(null, 1).kind());
        assertThrows(IllegalArgumentException.class, () -> Job51ApplicationFeedback.parse("投递成功", 0));
    }
}
