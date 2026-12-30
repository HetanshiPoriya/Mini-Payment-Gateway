package com.tinypay.payments.query;

import com.tinypay.common.web.ApiException;
import jakarta.persistence.criteria.Predicate;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

/** Newest-first listing with a cursor, which stays fast and stable while new rows arrive. */
public record Page<T>(List<T> items, String nextCursor) {

    private static final Sort NEWEST = Sort.by(Sort.Direction.DESC, "createdAt", "id");
    private static final long LATEST = Instant.parse("9999-12-31T23:59:59Z").getEpochSecond();

    public record Filter(UUID merchantId, Enum<?> status, Long from, Long to, String cursor, Integer limit) {}

    public static <E, V> Page<V> load(JpaSpecificationExecutor<E> repository, Filter f, Function<E, V> view,
            Function<E, Instant> createdAt, Function<E, String> id) {
        int limit = f.limit() == null ? 20 : Math.max(1, Math.min(100, f.limit()));
        checkTime("from", f.from());
        checkTime("to", f.to());
        Specification<E> matches = (root, query, cb) -> {
            List<Predicate> all = new ArrayList<>();
            all.add(cb.equal(root.get("merchantId"), f.merchantId()));
            if (f.status() != null) {
                all.add(cb.equal(root.get("status"), f.status()));
            }
            if (f.from() != null) {
                all.add(cb.greaterThanOrEqualTo(root.<Instant>get("createdAt"), Instant.ofEpochSecond(f.from())));
            }
            if (f.to() != null) {
                all.add(cb.lessThan(root.<Instant>get("createdAt"), Instant.ofEpochSecond(f.to())));
            }
            if (f.cursor() != null) {
                String[] parts = decode(f.cursor());
                Instant at = Instant.EPOCH.plus(Long.parseLong(parts[0]), ChronoUnit.MICROS);
                all.add(cb.or(cb.lessThan(root.<Instant>get("createdAt"), at),
                        cb.and(cb.equal(root.get("createdAt"), at), cb.lessThan(root.<String>get("id"), parts[1]))));
            }
            return cb.and(all.toArray(Predicate[]::new));
        };
        List<E> rows = repository.findBy(matches, q -> q.sortBy(NEWEST).limit(limit + 1).all());
        boolean more = rows.size() > limit;
        List<E> page = more ? rows.subList(0, limit) : rows;
        String next = null;
        if (more) {
            E last = page.getLast();
            String raw = ChronoUnit.MICROS.between(Instant.EPOCH, createdAt.apply(last)) + ":" + id.apply(last);
            next = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return new Page<>(page.stream().map(view).toList(), next);
    }

    /** Java and PostgreSQL both fail on times far outside the calendar, so those are refused here. */
    private static void checkTime(String name, Long seconds) {
        if (seconds != null && (seconds < 0 || seconds > LATEST)) {
            throw ApiException.badRequest("invalid_parameter", name + " must be a Unix time in seconds", name);
        }
    }

    private static String[] decode(String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split(":", 2);
            Long.parseLong(parts[0]);
            if (parts.length == 2) {
                return parts;
            }
        } catch (IllegalArgumentException e) {
            // handled below
        }
        throw ApiException.badRequest("invalid_cursor", "The cursor is not valid", "cursor");
    }
}
