package co.datapipelines.auth

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager

/**
 * Bean wiring for the local password accounts slice (auth.md §5A) — a sibling of
 * [AuthConfiguration] rather than more methods on it, so each configuration class
 * stays within the house size limits. Every bean exists unconditionally and is
 * inert when `datapipelines.auth.local.enabled` is false: the login controller
 * answers 404, the seeder returns before touching anything, and the password
 * service is only reachable behind admin/session checks — the bean graph stays
 * identical in every deployment.
 */
@Configuration
class LocalAuthConfiguration {
    @Bean
    fun localAuthService(
        userRepository: UserRepository,
        secretHasher: SecretHasher,
        authProperties: AuthProperties,
        auditLogger: AuditLogger,
    ): LocalAuthService = LocalAuthService(userRepository, secretHasher, authProperties, auditLogger)

    @Bean
    fun localAdminSeeder(
        userRepository: UserRepository,
        userService: UserService,
        secretHasher: SecretHasher,
        authProperties: AuthProperties,
        auditLogger: AuditLogger,
        @Qualifier("metadataTransactionManager") transactionManager: ObjectProvider<PlatformTransactionManager>,
    ): LocalAdminSeeder =
        LocalAdminSeeder(
            userRepository = userRepository,
            userService = userService,
            secretHasher = secretHasher,
            authProperties = authProperties,
            auditLogger = auditLogger,
            transactionManager = transactionManager.getIfAvailable(),
        )

    @Suppress("LongParameterList") // the wiring bean — every parameter is an @Bean reference (019 precedent)
    @Bean
    fun localPasswordService(
        userRepository: UserRepository,
        userService: UserService,
        secretHasher: SecretHasher,
        authCache: AuthCache,
        auditLogger: AuditLogger,
        authProperties: AuthProperties,
        mailNotices: MailNotices,
        @Qualifier("metadataTransactionManager") transactionManager: ObjectProvider<PlatformTransactionManager>,
    ): LocalPasswordService =
        LocalPasswordService(
            userRepository = userRepository,
            userService = userService,
            secretHasher = secretHasher,
            authCache = authCache,
            auditLogger = auditLogger,
            authProperties = authProperties,
            mailNotices = mailNotices,
            transactionManager = transactionManager.getIfAvailable(),
        )
}
