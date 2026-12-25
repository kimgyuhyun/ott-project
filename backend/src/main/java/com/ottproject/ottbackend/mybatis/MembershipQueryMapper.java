package com.ottproject.ottbackend.mybatis;

import com.ottproject.ottbackend.dto.MembershipPlanDto;
import com.ottproject.ottbackend.dto.UserMembershipDto;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * MembershipQueryMapper
 *
 * 큰 흐름
 * - 멤버십 플랜/내 구독 상태 조회를 담당하는 MyBatis 매퍼.
 *
 * 메서드 개요
 * - listPlans: 플랜 목록
 * - findMyMembership: 사용자 현재 구독 상태(갱신 유예 중인 구독 포함)
 */
@Mapper
public interface MembershipQueryMapper { // MyBatis 매퍼
    List<MembershipPlanDto> listPlans(); // 플랜 목록

    default UserMembershipDto findMyMembership(Long userId, LocalDateTime now) { // 내 멤버십 단건
        return selectMyMembership(userId, now, now.minus(MembershipSubscription.RENEWAL_GRACE));
    }

    UserMembershipDto selectMyMembership(
            @Param("userId") Long userId, @Param("now") LocalDateTime now, @Param("graceFrom") LocalDateTime graceFrom);
}
