package com.udnahc.opentasks.domain.usecase.auth

import com.udnahc.opentasks.data.auth.AuthTokenStore
import com.udnahc.opentasks.data.auth.TokenStorageWarning

class ObserveTokenStorageWarningUseCase(
    private val tokenStore: AuthTokenStore,
) {
    operator fun invoke(): TokenStorageWarning? = tokenStore.storageWarning
}
