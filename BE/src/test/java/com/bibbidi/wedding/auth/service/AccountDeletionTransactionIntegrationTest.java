package com.bibbidi.wedding.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.willThrow;

import com.bibbidi.wedding.auth.persistence.JpaRefreshSessionRepository;
import com.bibbidi.wedding.auth.token.BibbidiTokenIssuer;
import com.bibbidi.wedding.checklist.persistence.JpaAppointmentEntity;
import com.bibbidi.wedding.checklist.persistence.JpaAppointmentRepository;
import com.bibbidi.wedding.common.domain.UserRole;
import com.bibbidi.wedding.common.domain.UserStatus;
import com.bibbidi.wedding.checklist.domain.ChecklistItemStatus;
import com.bibbidi.wedding.checklist.persistence.JpaChecklistEntity;
import com.bibbidi.wedding.checklist.persistence.JpaChecklistItemEntity;
import com.bibbidi.wedding.checklist.persistence.JpaChecklistItemRepository;
import com.bibbidi.wedding.checklist.persistence.JpaChecklistRepository;
import com.bibbidi.wedding.support.TestDatabaseLocks;
import com.bibbidi.wedding.user.persistence.JpaUserEntity;
import com.bibbidi.wedding.user.persistence.JpaUserRepository;
import com.bibbidi.wedding.user.service.UserService;
import java.time.LocalDate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.jdbc.Sql;

@SpringBootTest
@ActiveProfiles("test")
@ResourceLock(TestDatabaseLocks.SPRING_TEST)
@Sql("/fixtures/legacy-account-fixture.sql")
class AccountDeletionTransactionIntegrationTest {

    @Autowired
    private UserService userService;

    @Autowired
    private WithdrawalService withdrawalService;

    @Autowired
    private LegacyAccountTransferService legacyAccountTransferService;

    @Autowired
    private BibbidiTokenIssuer bibbidiTokenIssuer;

    @Autowired
    private JpaRefreshSessionRepository jpaRefreshSessionRepository;

    @MockitoSpyBean
    private JpaUserRepository jpaUserRepository;

    @Autowired
    private JpaChecklistRepository jpaChecklistRepository;

    @Autowired
    private JpaChecklistItemRepository jpaChecklistItemRepository;

    @Autowired
    private JpaAppointmentRepository jpaAppointmentRepository;

    private JpaUserEntity user;
    private JpaChecklistEntity checklist;
    private JpaChecklistItemEntity checklistItem;
    private JpaAppointmentEntity appointment;

    @BeforeEach
    void setUp() {
        user = jpaUserRepository.saveAndFlush(
                new JpaUserEntity(null, "bibbidi", UserStatus.ACTIVE, UserRole.NORMAL, null, null)
        );
        checklist = jpaChecklistRepository.saveAndFlush(new JpaChecklistEntity(null, user.id()));
        checklistItem = jpaChecklistItemRepository.saveAndFlush(
                new JpaChecklistItemEntity(null, checklist, 1L, 100L, "계약서 확인", ChecklistItemStatus.PREV)
        );
        appointment = jpaAppointmentRepository.saveAndFlush(
                new JpaAppointmentEntity(
                        null, checklistItem.id(), "웨딩홀 상담", LocalDate.of(2026, 9, 1),
                        null, null, null, null, false, false
                )
        );
    }

    @AfterEach
    void cleanUp() {
        jpaRefreshSessionRepository.deleteAllInBatch();
        jpaAppointmentRepository.deleteAllInBatch();
        jpaChecklistItemRepository.deleteAllInBatch();
        jpaChecklistRepository.deleteAllInBatch();
        jpaUserRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("탈퇴하면 사용자와 체크리스트의 일정·할 일을 모두 삭제한다")
    void shouldDeleteAllUserDataOnWithdrawal() {
        withdrawalService.withdraw(user.id(), bibbidiTokenIssuer.issueDeleteGrantToken(user.id()));

        assertThat(jpaUserRepository.findById(user.id())).isEmpty();
        assertThat(jpaChecklistRepository.findById(checklist.id())).isEmpty();
        assertThat(jpaChecklistItemRepository.findById(checklistItem.id())).isEmpty();
        assertThat(jpaAppointmentRepository.findById(appointment.id())).isEmpty();
    }

    @Test
    @DisplayName("탈퇴 중 사용자 삭제가 실패하면 먼저 삭제한 체크리스트와 일정·할 일도 롤백한다")
    void shouldRollbackAllDeletedDataWhenWithdrawalFails() {
        willThrow(new IllegalStateException("user deletion failed"))
                .given(jpaUserRepository).deleteByUserId(user.id());

        assertThatThrownBy(() -> withdrawalService.withdraw(
                user.id(), bibbidiTokenIssuer.issueDeleteGrantToken(user.id())))
                .isInstanceOf(DataAccessException.class)
                .hasRootCauseMessage("user deletion failed");

        assertThat(jpaUserRepository.findById(user.id())).isPresent();
        assertThat(jpaChecklistRepository.findById(checklist.id())).isPresent();
        assertThat(jpaChecklistItemRepository.findById(checklistItem.id())).isPresent();
        assertThat(jpaAppointmentRepository.findById(appointment.id())).isPresent();
    }

    @Test
    @DisplayName("계정 이전 시 새 회원의 데이터를 삭제하고 기존 회원의 체크리스트는 유지한다")
    void shouldDeleteOnlySourceUserDataOnTransfer() {
        Long legacyUserId = userService.findPasswordLoginInfo("기존회원").orElseThrow().userId();
        JpaChecklistEntity legacyChecklist = jpaChecklistRepository.saveAndFlush(
                new JpaChecklistEntity(null, legacyUserId));

        legacyAccountTransferService.transfer(user.id(), "기존회원", "bibbidi1234");

        assertThat(jpaUserRepository.findById(user.id())).isEmpty();
        assertThat(jpaChecklistRepository.findById(checklist.id())).isEmpty();
        assertThat(jpaChecklistItemRepository.findById(checklistItem.id())).isEmpty();
        assertThat(jpaAppointmentRepository.findById(appointment.id())).isEmpty();
        assertThat(jpaUserRepository.findById(legacyUserId)).isPresent();
        assertThat(jpaChecklistRepository.findById(legacyChecklist.id())).isPresent();
    }

    @Test
    @DisplayName("계정 이전 중 사용자 삭제가 실패하면 체크리스트 삭제와 기존 회원 변경을 롤백한다")
    void shouldRollbackAllDeletedDataWhenTransferFails() {
        Long legacyUserId = userService.findPasswordLoginInfo("기존회원").orElseThrow().userId();
        willThrow(new IllegalStateException("user deletion failed"))
                .given(jpaUserRepository).deleteByUserId(user.id());

        assertThatThrownBy(() -> legacyAccountTransferService.transfer(user.id(), "기존회원", "bibbidi1234"))
                .isInstanceOf(DataAccessException.class)
                .hasRootCauseMessage("user deletion failed");

        assertThat(jpaUserRepository.findById(user.id())).isPresent();
        assertThat(jpaChecklistRepository.findById(checklist.id())).isPresent();
        assertThat(jpaChecklistItemRepository.findById(checklistItem.id())).isPresent();
        assertThat(jpaAppointmentRepository.findById(appointment.id())).isPresent();
        assertThat(userService.findPasswordLoginInfo("기존회원").orElseThrow().userId()).isEqualTo(legacyUserId);
    }
}
