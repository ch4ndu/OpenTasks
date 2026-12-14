package com.udnahc.opentasks.domain.usecase.account

import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.BackendConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

class GetBackendConfigUseCase(private val accountRepository: AccountRepository) {
    operator fun invoke(): Flow<BackendConfig?> = flow { emit(accountRepository.getBackendConfig()) }
}
