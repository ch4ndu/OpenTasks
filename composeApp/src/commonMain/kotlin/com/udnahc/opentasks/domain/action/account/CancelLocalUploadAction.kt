package com.udnahc.opentasks.domain.action.account

import com.udnahc.opentasks.data.auth.AccountRepository

class CancelLocalUploadAction(
    private val accountRepository: AccountRepository,
) {
    suspend operator fun invoke() = accountRepository.cancelLocalUpload()
}
