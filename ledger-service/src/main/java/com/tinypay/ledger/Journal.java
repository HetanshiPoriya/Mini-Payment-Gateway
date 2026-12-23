package com.tinypay.ledger;

import java.util.ArrayList;
import java.util.List;

/** One money movement: lines whose debits and credits must be equal. */
public record Journal(String sourceType, String sourceId, String description, List<Line> lines) {

    public record Line(char direction, String accountId, long amount) {}

    public static Builder of(String sourceType, String sourceId, String description) {
        return new Builder(sourceType, sourceId, description);
    }

    public long total(char direction) {
        return lines.stream().filter(l -> l.direction() == direction).mapToLong(Line::amount)
                .reduce(0, Math::addExact);
    }

    public static final class Builder {

        private final String sourceType;
        private final String sourceId;
        private final String description;
        private final List<Line> lines = new ArrayList<>();

        private Builder(String sourceType, String sourceId, String description) {
            this.sourceType = sourceType;
            this.sourceId = sourceId;
            this.description = description;
        }

        public Builder debit(String account, long amount) {
            return line('D', account, amount);
        }

        public Builder credit(String account, long amount) {
            return line('C', account, amount);
        }

        private Builder line(char direction, String account, long amount) {
            if (amount < 0) {
                throw new IllegalArgumentException("Negative ledger amount " + amount + " for " + account);
            }
            if (amount > 0) { // a zero fee needs no line
                lines.add(new Line(direction, account, amount));
            }
            return this;
        }

        public Journal build() {
            return new Journal(sourceType, sourceId, description, List.copyOf(lines));
        }
    }
}
