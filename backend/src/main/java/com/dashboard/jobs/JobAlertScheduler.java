package com.dashboard.jobs;

import com.dashboard.service.EmailService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.time.Instant;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeParseException;

@Component
public class JobAlertScheduler {

    @Autowired private AdzunaPoller adzunaPoller;
    @Autowired private SeenJobRepository seenJobRepository;
    @Autowired private EmailService emailService;

    private static final String ALERT_EMAIL = "cyrrilann@gmail.com";
    private static final int MAX_EMAILS_PER_CYCLE = 10;
    private static final Duration MAX_JOB_AGE = Duration.ofHours(48);
    private final Clock clock;

    public JobAlertScheduler() {
        this(Clock.systemUTC());
    }

    // Fixed clocks let tests verify the exact 48-hour boundary.
    JobAlertScheduler(Clock clock) {
        this.clock = clock;
    }

    // Companies where a matching Summer 2027 internship should stand out immediately.
    // Keep this list small and easy to edit.
    private static final List<String> TARGET_COMPANIES = List.of(
        "adobe",
        "airbnb",
        "amazon",
        "american express",
        "apple",
        "astranis",
        "atlassian",
        "block",
        "bloomberg",
        "capital one",
        "cisco",
        "coinbase",
        "databricks",
        "datadog",
        "doordash",
        "dropbox",
        "ebay",
        "figma",
        "fidelity",
        "google",
        "grow therapy",
        "hubspot",
        "ibm",
        "intuit",
        "jpmorgan",
        "linkedin",
        "lyft",
        "mastercard",
        "meta",
        "microsoft",
        "mongodb",
        "netflix",
        "notion",
        "nvidia",
        "oracle",
        "palantir",
        "paypal",
        "reddit",
        "rippling",
        "robinhood",
        "salesforce",
        "servicenow",
        "shopify",
        "snowflake",
        "spotify",
        "stripe",
        "tiktok",
        "uber",
        "visa",
        "walmart"
    );
    @Scheduled(fixedRate = 600000)
    public void pollForNewJobs() {
        int emailsSentThisCycle = pollAdzuna();

        System.out.println("Job poll complete. Emails sent this cycle: " + emailsSentThisCycle);
    }

    private static final int MAX_EMAILS_PER_DAY = 15;

    private int pollAdzuna() {
        int sent = 0;
        List<AdzunaPosting> jobs = adzunaPoller.fetchJobs();
        String sourceKey = "Adzuna-Discovery";
        boolean firstRun = seenJobRepository.countByCompanyName(sourceKey) == 0;
        java.time.Instant dayStart = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
            .atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        java.time.Instant dayEnd = dayStart.plus(1, java.time.temporal.ChronoUnit.DAYS);
        long sentToday = seenJobRepository.countByAlertedAtGreaterThanEqualAndAlertedAtLessThan(dayStart, dayEnd);

        int invalid = 0, stale = 0, future = 0, duplicates = 0, baselined = 0;
        boolean capped = false, emailFailed = false;
        for (AdzunaPosting job : jobs) {
            Instant postedAt;
            try {
                postedAt = Instant.parse(job.created());
            } catch (DateTimeParseException | NullPointerException e) {
                invalid++;
                System.out.println("Skipping job with invalid creation date: " + job.id());
                continue;
            }
            // Use the same reference time for eligibility and the email age.
            Instant now = clock.instant();
            if (!isFresh(postedAt, now)) {
                if (postedAt.isAfter(now)) future++; else stale++;
                System.out.println("Skipping job outside freshness window: " + job.id() + " created=" + postedAt);
                continue;
            }
            String fingerprint = fingerprint(job);
            boolean sameId = seenJobRepository.existsByCompanyNameAndExternalJobId(sourceKey, job.id());
            boolean sameOpening = seenJobRepository.existsByFingerprint(fingerprint);
            if (sameId || sameOpening) {
                duplicates++;
                continue;
            }

            // Preserve existing first-run policy: baseline even fresh jobs without emailing.
            if (firstRun) {
                seenJobRepository.save(new SeenJob(sourceKey, job.id(), job.title(), job.url(),
                    fingerprint, job.location(), null));
                baselined++;
                continue;
            }

            // Don't mark unalerted jobs as seen: they remain eligible next scan/day.
            if (sent >= MAX_EMAILS_PER_CYCLE || sentToday >= MAX_EMAILS_PER_DAY) {
                capped = true;
                break;
            }
            try {
                sendAlertEmail(job.company(), job.title(), job.url(), postedAt, now);
            } catch (RuntimeException e) {
                emailFailed = true;
                System.err.println("Stopping alerts after email failure: " + e.getMessage());
                break;
            }
            seenJobRepository.save(new SeenJob(sourceKey, job.id(), job.title(), job.url(),
                fingerprint, job.location(), java.time.Instant.now()));
            sent++;
            sentToday++;
        }
        // Counts cover inspected jobs only; a cap or email failure can stop the scan early.
        System.out.printf("Adzuna summary: fetched=%d invalid=%d stale=%d future=%d duplicates=%d baselined=%d alerted=%d capped=%b emailFailed=%b%n",
            jobs.size(), invalid, stale, future, duplicates, baselined, sent, capped, emailFailed);
        return sent;
    }

    // Provider creation time is not necessarily the employer's original posting time.
    // Reject unknown timezone formats rather than guessing; exactly 48 hours is eligible.
    static boolean isFresh(Instant postedAt, Instant now) {
        return !postedAt.isAfter(now) && !postedAt.isBefore(now.minus(MAX_JOB_AGE));
    }

    // Distinct locations remain distinct opportunities. Normalization removes harmless
    // differences in punctuation/capitalization, but does not erase location.
    private String fingerprint(AdzunaPosting job) {
        return normalize(job.company()) + "|" + normalize(job.title()) + "|" + normalize(job.location());
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[^a-z0-9]+", " ").trim().replaceAll("\\s+", " ");
    }

    private void sendAlertEmail(String companyName, String title, String url, Instant postedAt, Instant now) {
        long ageHours = Duration.between(postedAt, now).toHours();
        String ageLabel = ageHours == 0 ? "Less than 1 hour ago" : ageHours + (ageHours == 1 ? " hour ago" : " hours ago");
        String priorityLabel = getPriorityLabel(companyName, title);
        boolean highPriority = priorityLabel != null;

        String heading = highPriority ? priorityLabel : "🚨 New Opening";
        String subject = highPriority
            ? priorityLabel + " — " + companyName
            : "New opening at " + companyName;

        String content = "<div style='margin-bottom:16px;'>" +
            "<h2 style='margin:0 0 12px;color:#e8e8f0;font-size:14px;font-weight:700;'>" + heading + "</h2>" +
            "<a href='" + url + "' style='display:block;background:#1a1a24;border:1px solid #2a2a3a;border-radius:8px;padding:14px 16px;text-decoration:none;'>" +
            "<span style='color:#e8e8f0;font-size:14px;font-weight:600;'>" + title + "</span><br>" +
            "<span style='color:#6c63ff;font-size:12px;'>" + companyName + " → View & Apply</span><br>" +
            "<span style='color:#a0a0b0;font-size:12px;'>Adzuna creation date: " + postedAt + " (" + ageLabel + ")</span>" +
            "</a></div>";

        String html = EmailService.baseTemplate(content, highPriority ? "High Priority Job Alert" : "New Job Alert");
        emailService.sendHtmlEmail(ALERT_EMAIL, subject, html);
        System.out.println((highPriority ? "HIGH PRIORITY alert sent: " : "Alert sent: ") + companyName + " — " + title);
    }

    // Returns a special label for strong 2027 internship or co-op matches.
    // null means it is still a normal alert. No jobs are filtered out.
    private String getPriorityLabel(String companyName, String title) {
        String company = companyName.toLowerCase();
        String jobTitle = title.toLowerCase();

        boolean targetCompany = TARGET_COMPANIES.stream().anyMatch(company::contains);
        boolean is2027Internship = jobTitle.contains("2027") && (jobTitle.contains("intern")
            || jobTitle.contains("co-op") || jobTitle.contains("coop") || jobTitle.contains("co op"));

        if (!targetCompany || !is2027Internship) {
            return null;
        }

        boolean isSwe = jobTitle.contains("software")
            || jobTitle.contains("engineer")
            || jobTitle.contains("developer");

        boolean isPm = jobTitle.contains("product manager")
            || jobTitle.contains("product management")
            || jobTitle.contains("product intern");

        if (isPm) return "🔥 PM TARGET";
        if (isSwe) return "🔥 SWE TARGET";

        return "🔥 HIGH PRIORITY";
    }
}
