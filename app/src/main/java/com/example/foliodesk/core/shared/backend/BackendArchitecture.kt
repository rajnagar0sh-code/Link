package com.example.foliodesk.core.shared.backend

import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.UserPreferences
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingRequest

/**
 * Platform-independent backend architecture abstractions usable by Android, iOS, Windows, macOS, Linux, and Web.
 * No secrets are embedded here. In Phase 1, cloud services explicitly report NotConfigured rather than faking results.
 */
enum class EnvironmentTier(
    val id: String,
    val displayName: String,
    val apiBaseUrlTemplate: String
) {
    DEVELOPMENT(
        id = "development",
        displayName = "Development",
        apiBaseUrlTemplate = "https://dev.api.foliodesk.invalid/v1"
    ),
    STAGING(
        id = "staging",
        displayName = "Staging",
        apiBaseUrlTemplate = "https://staging.api.foliodesk.invalid/v1"
    ),
    PRODUCTION(
        id = "production",
        displayName = "Production",
        apiBaseUrlTemplate = "https://api.foliodesk.invalid/v1"
    );

    companion object {
        fun fromId(id: String): EnvironmentTier =
            entries.firstOrNull { it.id == id } ?: DEVELOPMENT
    }
}

data class BackendEnvironmentConfig(
    val tier: EnvironmentTier,
    val isProvisioned: Boolean = false,
    val timeoutSeconds: Int = 30
)

sealed interface BackendResult<out T> {
    data class Success<T>(val data: T) : BackendResult<T>
    data class NotConfigured(val capabilityName: String) : BackendResult<Nothing>
    data class Error(val code: String, val message: String) : BackendResult<Nothing>
}

data class UserProfile(
    val userId: String,
    val displayName: String?,
    val email: String?,
    val planId: String
)

data class SubscriptionEntitlement(
    val planId: String,
    val isProActive: Boolean,
    val monthlyCloudCreditsRemaining: Int
)

interface AuthService {
    suspend fun getCurrentSession(): BackendResult<UserProfile?>
    suspend fun signOut(): BackendResult<Unit>
}

interface UserAccountService {
    suspend fun fetchProfile(): BackendResult<UserProfile>
}

interface RemoteProcessingApi {
    suspend fun enqueueRemoteJob(request: ProcessingRequest): BackendResult<ProcessingJob>
    suspend fun getRemoteJobStatus(jobId: String): BackendResult<ProcessingJob>
}

interface TempFileStorageApi {
    suspend fun requestUploadSlot(fileSizeBytes: Long, mimeType: String): BackendResult<String>
    suspend fun requestDownloadUrl(artifactId: String): BackendResult<String>
}

interface DocumentHistorySyncApi {
    suspend fun pullRecentMetadata(): BackendResult<List<DocumentItem>>
    suspend fun pushRecentMetadata(items: List<DocumentItem>): BackendResult<Unit>
}

interface PreferencesSyncApi {
    suspend fun syncPreferences(preferences: UserPreferences): BackendResult<UserPreferences>
}

interface WorkflowSyncApi {
    suspend fun pullWorkflows(): BackendResult<List<WorkflowDefinition>>
    suspend fun pushWorkflow(workflow: WorkflowDefinition): BackendResult<Unit>
}

interface SubscriptionService {
    suspend fun fetchEntitlement(): BackendResult<SubscriptionEntitlement>
}

interface AiOperationApi {
    suspend fun requestDocumentAnalysis(jobId: String, promptKey: String): BackendResult<String>
}

interface BackendGateway {
    val config: BackendEnvironmentConfig
    val auth: AuthService
    val accounts: UserAccountService
    val remoteProcessing: RemoteProcessingApi
    val tempStorage: TempFileStorageApi
    val documentSync: DocumentHistorySyncApi
    val preferencesSync: PreferencesSyncApi
    val workflowSync: WorkflowSyncApi
    val subscriptions: SubscriptionService
    val aiOperations: AiOperationApi
}

/**
 * Honest Phase 1 backend gateway: every endpoint returns [BackendResult.NotConfigured]
 * until real cloud infrastructure is provisioned in a later phase.
 */
class UnconfiguredBackendGateway(
    override val config: BackendEnvironmentConfig
) : BackendGateway {
    override val auth = object : AuthService {
        override suspend fun getCurrentSession() = BackendResult.NotConfigured("Authentication")
        override suspend fun signOut() = BackendResult.NotConfigured("Authentication")
    }
    override val accounts = object : UserAccountService {
        override suspend fun fetchProfile() = BackendResult.NotConfigured("User Accounts")
    }
    override val remoteProcessing = object : RemoteProcessingApi {
        override suspend fun enqueueRemoteJob(request: ProcessingRequest) =
            BackendResult.NotConfigured("Remote Document Processing")

        override suspend fun getRemoteJobStatus(jobId: String) =
            BackendResult.NotConfigured("Processing Job Management")
    }
    override val tempStorage = object : TempFileStorageApi {
        override suspend fun requestUploadSlot(fileSizeBytes: Long, mimeType: String) =
            BackendResult.NotConfigured("Temporary Cloud File Storage")

        override suspend fun requestDownloadUrl(artifactId: String) =
            BackendResult.NotConfigured("Output Artifact Retrieval")
    }
    override val documentSync = object : DocumentHistorySyncApi {
        override suspend fun pullRecentMetadata() = BackendResult.NotConfigured("Document History Sync")
        override suspend fun pushRecentMetadata(items: List<DocumentItem>) =
            BackendResult.NotConfigured("Document History Sync")
    }
    override val preferencesSync = object : PreferencesSyncApi {
        override suspend fun syncPreferences(preferences: UserPreferences) =
            BackendResult.NotConfigured("Preferences Sync")
    }
    override val workflowSync = object : WorkflowSyncApi {
        override suspend fun pullWorkflows() = BackendResult.NotConfigured("Workflow Sync")
        override suspend fun pushWorkflow(workflow: WorkflowDefinition) =
            BackendResult.NotConfigured("Workflow Sync")
    }
    override val subscriptions = object : SubscriptionService {
        override suspend fun fetchEntitlement() = BackendResult.NotConfigured("Subscription Management")
    }
    override val aiOperations = object : AiOperationApi {
        override suspend fun requestDocumentAnalysis(jobId: String, promptKey: String) =
            BackendResult.NotConfigured("AI Operations")
    }
}
