package io.github.heartfire.policytong.policy.retrieval;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PolicyRegionScopeTest {
    private static final Set<String> KNOWN = Set.of(
            "广东省", "深圳市", "南山区", "福田区", "杭州市", "西湖区", "上海市", "浦东新区", "北京市", "海淀区", "朝阳区", "门头沟区");

    @Test void detectsMostSpecificRegionFromQuestion() {
        assertEquals("南山区", PolicyRegionScope.singleRequestedRegion("我在广东省深圳市南山区申请补贴", KNOWN));
        assertEquals("海淀区", PolicyRegionScope.singleRequestedRegion("北京市海淀区灵活就业补贴需要什么材料？", KNOWN));
        assertEquals("门头沟区", PolicyRegionScope.singleRequestedRegion("咨询门头沟区的政策", KNOWN));
        assertEquals("浦东新区", PolicyRegionScope.singleRequestedRegion("浦东新区有什么补贴", KNOWN));
        assertEquals("北京市", PolicyRegionScope.singleRequestedRegion("北京市的政策有哪些？", KNOWN));
    }

    @Test void returnsNullWhenAmbiguousOrUnrecognized() {
        assertNull(PolicyRegionScope.singleRequestedRegion("深圳市和杭州市的政策对比", KNOWN));
        assertNull(PolicyRegionScope.singleRequestedRegion("你好", KNOWN));
        assertNull(PolicyRegionScope.singleRequestedRegion("普惠政策有哪些？", KNOWN));
    }

    @Test void fallbackWithoutDictionaryStillRecognizesCommonNames() {
        assertEquals("南山区", PolicyRegionScope.singleRequestedRegion("南山区有什么补贴？", Set.of()));
        assertEquals("西湖区", PolicyRegionScope.singleRequestedRegion("杭州市西湖区怎么办理？", Set.of()));
        assertNull(PolicyRegionScope.singleRequestedRegion("有哪些区有补贴？", Set.of()));
    }

    @Test void rewriteMustPreserveExplicitRegion() {
        assertTrue(PolicyRegionScope.preservesExplicitRegion("朝阳区补贴怎么领？", "北京市朝阳区补贴怎么领？", KNOWN));
        assertFalse(PolicyRegionScope.preservesExplicitRegion("朝阳区补贴怎么领？", "海淀区补贴怎么领？", KNOWN));
        assertFalse(PolicyRegionScope.preservesExplicitRegion("朝阳区补贴怎么领？", "补贴怎么领？", KNOWN));
        assertTrue(PolicyRegionScope.preservesExplicitRegion("补贴怎么领？", "北京市补贴怎么领？", KNOWN));
    }

    @Test void filtersSameLevelSiblingButKeepsParentAndMultiRegionDocuments() {
        assertTrue(PolicyRegionScope.isOtherRegion("南山区", "福田区", "福田区补贴办法", "深圳市福田区人民政府", KNOWN));
        assertFalse(PolicyRegionScope.isOtherRegion("南山区", "南山区", "南山区补贴办法", "深圳市南山区人民政府", KNOWN));
        assertFalse(PolicyRegionScope.isOtherRegion("南山区", "深圳市", "深圳市就业补贴办法", "深圳市人力资源和社会保障局", KNOWN));
        assertFalse(PolicyRegionScope.isOtherRegion("南山区", "广东省", "广东省就业补贴办法", "广东省人力资源和社会保障厅", KNOWN));
        assertFalse(PolicyRegionScope.isOtherRegion("南山区", "广东省", "关于南山区补贴的通知", "广东省人民政府、深圳市南山区人民政府", KNOWN));
    }

    @Test void parsesRegionChainsFromStructuredMetadata() {
        assertEquals(java.util.List.of("北京市", "海淀区"),
                PolicyRegionScope.leadingRegions("中共北京市海淀区委员会宣传部"));
        assertEquals(java.util.List.of("北京市"), PolicyRegionScope.leadingRegions("北京市人力资源和社会保障局"));
        assertEquals(java.util.List.of("海淀区"), PolicyRegionScope.leadingRegions("海淀区灵活就业补贴办法"));
        assertEquals(1, PolicyRegionScope.level("广东省"));
        assertEquals(2, PolicyRegionScope.level("深圳市"));
        assertEquals(3, PolicyRegionScope.level("南山区"));
    }
}
