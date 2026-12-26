package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.common.Outcome
import io.github.eslamasabry.oc.core.common.ids.ProfileId

/**
 * The provider-model discovery state per profile: non-secret managed lists in preferences, keys and prior model
 * snapshots in the encrypted `SecretStore`. Implementations must never log values and must keep keys out of
 * preferences.
 */
public interface ProviderModelStateStore {
    public suspend fun read(profile: ProfileId): ProviderModelState

    public suspend fun writeManaged(profile: ProfileId, managed: Map<String, ManagedModels>): Outcome<Unit>

    public suspend fun saveKey(profile: ProfileId, providerId: String, key: String): Outcome<Unit>

    public suspend fun removeKey(profile: ProfileId, providerId: String): Outcome<Unit>

    public suspend fun savePrior(profile: ProfileId, prior: Map<String, PriorModels>): Outcome<Unit>

    public suspend fun removePrior(profile: ProfileId, providerId: String): Outcome<Unit>
}

// Profile-scoped storage keys (the profile sweep owns them; never a secret in preferences).
public const val PROVIDER_MODEL_PREFS_PREFIX: String = "oc.providerModels."
public const val PROVIDER_MODEL_KEYS_SECRET_PREFIX: String = "oc.providerKeys."
public const val PROVIDER_MODEL_PRIOR_SECRET_PREFIX: String = "oc.providerModelsPrior."

public fun providerModelPrefsKey(profile: ProfileId): String = PROVIDER_MODEL_PREFS_PREFIX + profile.raw

public fun providerModelKeysSecret(profile: ProfileId): String = PROVIDER_MODEL_KEYS_SECRET_PREFIX + profile.raw

public fun providerModelPriorSecret(profile: ProfileId): String =
    PROVIDER_MODEL_PRIOR_SECRET_PREFIX + profile.raw
