package io.github.heartfire.policytong.policy.retrieval;

import java.time.LocalDate;
import java.util.Objects;

/**
 * 按库内收录的元数据判断政策在基准日的时效状态。
 * 只依据来源页面标注的实施/废止日期与有效性标注，不解析正文，也不把发布日期当作生效日期。
 */
public record PolicyEffectiveness(Status status, String basis) {

    public enum Status {
        EFFECTIVE("已施行"),
        NOT_YET_EFFECTIVE("尚未施行"),
        ABOLISHED("已废止"),
        UNKNOWN("资料未收录施行或废止日期");

        private final String label;

        Status(String label) { this.label = label; }

        public String label() { return label; }
    }

    public static PolicyEffectiveness evaluate(String validityStatus, LocalDate implementationDate,
                                               LocalDate abolitionDate, LocalDate asOf) {
        Objects.requireNonNull(asOf, "基准日不能为空");
        // 来源页面明确标注失效时优先按已废止处理
        if ("INVALID".equalsIgnoreCase(validityStatus)) {
            return new PolicyEffectiveness(Status.ABOLISHED, "来源页面标注失效");
        }
        // 废止日期到达基准日即视为已废止
        if (abolitionDate != null && !abolitionDate.isAfter(asOf)) {
            return new PolicyEffectiveness(Status.ABOLISHED, "废止日期 " + abolitionDate);
        }
        // 实施日期晚于基准日：即使来源标注 VALID 也只能判尚未施行
        if (implementationDate != null && implementationDate.isAfter(asOf)) {
            return new PolicyEffectiveness(Status.NOT_YET_EFFECTIVE, "实施日期 " + implementationDate);
        }
        // 有实施日期且已到，同时没有已发生的废止依据
        if (implementationDate != null) {
            return new PolicyEffectiveness(Status.EFFECTIVE, "实施日期 " + implementationDate);
        }
        return new PolicyEffectiveness(Status.UNKNOWN, "未收录实施日期或废止日期");
    }

    public String label() { return status.label(); }
}
