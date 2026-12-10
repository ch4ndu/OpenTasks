package com.udnahc.opentasks.domain.usecase.auth

import com.udnahc.opentasks.data.auth.AuthTokenStore

class ObserveTokenStorageWarningUseCase(
    private val tokenStore: AuthTokenStore,
) {
    operator fun invoke(): String? = tokenStore.storageWarning
}
