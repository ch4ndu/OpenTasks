package com.udnahc.opentasks.domain.action.account

import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.BackendConfig

class LoginAccountAction(
    private val accountRepository: AccountRepository,
) {
    suspend operator fun invoke(email: String, password: String): AccountSessionState =
        accountRepository.login(email, password)

    suspend operator fun invoke(config: BackendConfig, email: String, password: String): AccountSessionState =
        accountRepository.login(config, email, password)

    suspend fun reauthenticate(config: BackendConfig, email: String, password: String): AccountSessionState =
        accountRepository.reauthenticate(config, email, password)
}
