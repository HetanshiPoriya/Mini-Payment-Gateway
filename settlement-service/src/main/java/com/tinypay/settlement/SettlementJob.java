package com.tinypay.settlement;

import com.tinypay.settlement.Settlement.Draft;
import java.time.LocalDate;
import java.util.UUID;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobExecutionException;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.batch.item.support.IteratorItemReader;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.DefaultTransactionAttribute;

/** T+1 settlement: first work out what every merchant is owed, then pay it. */
@Configuration
public class SettlementJob {

    @Bean
    Job settlementBatch(JobRepository repository, Step buildSettlements, Step sendPayouts) {
        return new JobBuilder("settlementJob", repository).start(buildSettlements).next(sendPayouts).build();
    }

    /** Commits every 50 merchants. After a crash the reader simply no longer finds the finished ones. */
    @Bean
    Step buildSettlements(JobRepository repository, PlatformTransactionManager tx, SettlementRepository settlements,
            IteratorItemReader<UUID> merchantReader, ItemProcessor<UUID, Draft> calculator) {
        return new StepBuilder("buildSettlements", repository)
                .<UUID, Draft>chunk(50, tx)
                .reader(merchantReader)
                .processor(calculator)
                .writer(drafts -> drafts.forEach(settlements::save))
                .faultTolerant().retryLimit(3).retry(TransientDataAccessException.class)
                .build();
    }

    @Bean
    @StepScope
    IteratorItemReader<UUID> merchantReader(SettlementRepository settlements,
            @Value("#{jobParameters['date']}") LocalDate date) {
        return new IteratorItemReader<>(settlements.merchantsToSettle(date));
    }

    @Bean
    @StepScope
    ItemProcessor<UUID, Draft> calculator(SettlementRepository settlements,
            @Value("#{jobParameters['date']}") LocalDate date) {
        return merchant -> settlements.draft(merchant, date);
    }

    /** Runs without a surrounding transaction, because it calls the bank. */
    @Bean
    Step sendPayouts(JobRepository repository, PlatformTransactionManager tx, PayoutSender payouts) {
        var noTransaction = new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return new StepBuilder("sendPayouts", repository).tasklet((contribution, context) -> {
            payouts.sendAll();
            return RepeatStatus.FINISHED;
        }, tx).transactionAttribute(noTransaction).build();
    }

    @Component
    public static class Runner {

        private final JobLauncher launcher;
        private final JobRepository repository;
        private final Job job;

        public Runner(JobLauncher launcher, JobRepository repository, Job settlementBatch) {
            this.launcher = launcher;
            this.repository = repository;
            this.job = settlementBatch;
        }

        @Scheduled(cron = "0 0 2 * * *", zone = "Asia/Kolkata")
        @SchedulerLock(name = "settlement", lockAtMostFor = "2h")
        public void nightly() throws JobExecutionException {
            run(LocalDate.now(SettlementApplication.INDIA).minusDays(1));
        }

        /**
         * Safe to call again for the same date: a failed run resumes where it stopped, and a finished one
         * only retries payouts that did not go through.
         */
        public synchronized String run(LocalDate date) throws JobExecutionException {
            long attempt = 1;
            while (true) {
                JobParameters parameters = new JobParametersBuilder().addLocalDate("date", date)
                        .addLong("attempt", attempt).toJobParameters();
                JobExecution last = repository.getLastJobExecution(job.getName(), parameters);
                if (last == null || last.getStatus().isUnsuccessful()) {
                    return launcher.run(job, parameters).getStatus().name();
                }
                attempt++;
            }
        }
    }
}
