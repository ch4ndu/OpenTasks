package com.udnahc.opentasks.domain.action.account

import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.BackendConfig

class PrepareLocalUploadAction(
    private val accountRepository: AccountRepository,
) {
    suspend operator fun invoke(email: String, password: String) =
        accountRepository.prepareLocalUpload(email, password)

    suspend operator fun invoke(config: BackendConfig, email: String, password: String) =
        accountRepository.prepareLocalUpload(config, email, password)
}
