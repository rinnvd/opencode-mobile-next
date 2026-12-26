package io.github.eslamasabry.oc.engine.delivery.port

import io.github.eslamasabry.oc.core.common.ids.ProfileId

/** What a delivery-time gate says about the prompt waiting to go to [ProfileId]'s server. */
public sealed interface PromptPreflightResult {
    /** Send the prompt now, exactly as submitted. */
    public data object Pass : PromptPreflightResult

    /**
     * The server is restarting to load new supplier settings: keep this prompt queued (no request, no receipt) and
     * let the next connection's flush send it once.
     */
    public data object RetryAfterReconnect : PromptPreflightResult
}

/** Runs once before a prompt reaches the server (direct sends, retries and queued prompts). */
public fun interface PromptPreflight {
    public suspend fun beforePrompt(profile: ProfileId): PromptPreflightResult
}
