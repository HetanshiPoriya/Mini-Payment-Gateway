package com.tinypay.payments.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tinypay.common.web.ApiException;
import com.tinypay.payments.payment.Payment;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Root;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

class PageTest {

    @Test
    void ordinaryTimesAreAccepted() {
        assertThat(load(1_766_478_000L, 1_766_564_400L).items()).isEmpty();
        assertThat(load(null, null).nextCursor()).isNull();
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, Long.MAX_VALUE})
    void impossibleTimesAreTheCallersMistake(long time) {
        assertThatThrownBy(() -> load(time, null)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(400);
            assertThat(e.field()).isEqualTo("from");
        });
        assertThatThrownBy(() -> load(null, time)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.field()).isEqualTo("to"));
    }

    /** A repository that builds the query, as the real one would, and finds nothing. */
    @SuppressWarnings("unchecked")
    private static Page<Payment> load(Long from, Long to) {
        JpaSpecificationExecutor<Payment> repository = mock();
        when(repository.findBy(any(Specification.class), any())).thenAnswer(call -> {
            call.<Specification<Payment>>getArgument(0).toPredicate(mock(Root.class, RETURNS_DEEP_STUBS), null,
                    mock(CriteriaBuilder.class, RETURNS_DEEP_STUBS));
            return List.of();
        });
        return Page.load(repository, new Page.Filter(UUID.randomUUID(), null, from, to, null, null), p -> p,
                Payment::getCreatedAt, Payment::getId);
    }
}
