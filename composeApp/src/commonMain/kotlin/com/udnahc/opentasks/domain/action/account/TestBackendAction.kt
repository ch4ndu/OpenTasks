package com.udnahc.opentasks.domain.action.account

import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.accountFailure
import com.udnahc.opentasks.data.auth.canonicalPocketBaseOrigin

class TestBackendAction(private val accountRepository: AccountRepository) {
    suspend operator fun invoke(origin: String): BackendConfig.PocketBase {
        val canonical = canonicalPocketBaseOrigin(origin)
        return accountRepository.testBackend(canonical).takeIf { it.origin == canonical }
            ?: accountFailure(AccountFailure.UNSUPPORTED)
    }
}
