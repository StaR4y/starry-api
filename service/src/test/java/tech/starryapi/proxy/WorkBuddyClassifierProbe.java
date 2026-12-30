package tech.starryapi.proxy;

import java.time.Duration;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.allocation.AccountFailureScope;

/**
 * A way into {@code UpstreamFailureClassifier}, which is package-private: the verdict the real classifier gives a failure, as the
 * fields the routing and the pool act on. It exists for the test of a plugin whose answers are classified like any upstream's.
 */
public final class WorkBuddyClassifierProbe {

    private WorkBuddyClassifierProbe() {
    }

    /**
     * What the host does with a failure.
     *
     * @param statusCode the HTTP status the failure carried, or null for one that has none (a transport failure)
     * @param retryable whether the request may go on
     * @param crossAccount whether it may go to another account
     * @param scope what the failure counts against: the account, a model, the request...
     * @param cooldown how long what it counts against rests
     * @param permanentCredential whether the account's credential is judged gone for good (the host suspends the account)
     */
    public record Verdict(Integer statusCode, AccountPoolService.UpstreamErrorType type, boolean retryable, boolean crossAccount,
                          boolean circuitFailure, AccountFailureScope scope, Duration cooldown, boolean permanentCredential) {
    }

    public static Verdict classify(Throwable error, ProxyAccountEntity account) {
        UpstreamFailureClassifier.Classification classification = UpstreamFailureClassifier.classify(error, account);
        return new Verdict(classification.statusCode(), classification.type(), classification.retryable(),
            classification.crossAccountRetryAllowed(), classification.circuitFailure(), classification.scope(),
            classification.cooldown(), classification.permanentCredentialFailure());
    }
}
