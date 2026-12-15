package luna.mcp.server

import luna.mcp.data.McpClientRecord
import luna.mcp.data.McpClientRepository
import java.io.PrintStream
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Discord-independent CLI for managing Luna MCP client credentials, invoked as
 * `mcp-server client <subcommand>`.
 *
 * Subcommands:
 * - `client create --user-id <id> --name <name>`: provisions a client with a generated
 *   `client_id` and a high-entropy `client_secret` hashed via [McpOAuthSecurity].
 * - `client list`: lists clients without exposing secrets.
 * - `client reset-secret --client-id <id>`: rotates the secret hash and salt.
 * - `client revoke --client-id <id>`: deletes the client record and revokes its tokens.
 *
 * Plaintext secrets are printed to [out] exactly once and are never logged.
 */
class McpClientCli(
    private val clientRepository: McpClientRepository,
    private val tokenRevoker: (suspend (String) -> Unit)? = null,
) {
    private val secureRandom = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    suspend fun execute(
        args: List<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
    ): Int {
        val subcommand = args.firstOrNull() ?: return printUsage(err)
        val flags =
            try {
                parseFlags(args.drop(1))
            } catch (e: CliUsageException) {
                err.println("Error: ${e.message}")
                return printUsage(err)
            }
        return when (subcommand) {
            "create" -> {
                handleCreate(flags, out, err)
            }

            "list" -> {
                handleList(flags, out, err)
            }

            "reset-secret" -> {
                handleResetSecret(flags, out, err)
            }

            "revoke" -> {
                handleRevoke(flags, out, err)
            }

            else -> {
                err.println("Error: unknown subcommand '$subcommand'.")
                printUsage(err)
            }
        }
    }

    private suspend fun handleCreate(
        flags: Map<String, String>,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        val userId = flags["--user-id"]
        if (userId.isNullOrBlank()) {
            err.println("Error: --user-id is required and must not be blank.")
            return printUsage(err)
        }
        if (userId.length > MAX_USER_ID_LENGTH) {
            err.println("Error: --user-id exceeds the maximum length of $MAX_USER_ID_LENGTH characters.")
            return EXIT_USAGE
        }
        val clientName = flags["--name"]
        if (clientName.isNullOrBlank()) {
            err.println("Error: --name is required and must not be blank.")
            return printUsage(err)
        }
        if (clientName.length > MAX_CLIENT_NAME_LENGTH) {
            err.println("Error: --name exceeds the maximum length of $MAX_CLIENT_NAME_LENGTH characters.")
            return EXIT_USAGE
        }
        if (clientRepository.findByUserId(userId) != null) {
            err.println(
                "Error: a client already exists for user '$userId'. " +
                    "Use 'client reset-secret' or 'client revoke' first.",
            )
            return EXIT_FAILURE
        }

        val clientId = generateClientId()
        val secret = generateSecret()
        val salt = generateSalt()
        val now = System.currentTimeMillis()
        clientRepository.createClient(
            McpClientRecord(
                clientId = clientId,
                userId = userId,
                clientName = clientName.trim(),
                secretHash = McpOAuthSecurity.hashSecret(secret, salt),
                secretSalt = salt,
                createdAt = now,
                updatedAt = now,
            ),
        )

        out.println("MCP client created for user '$userId'.")
        out.println("client_id: $clientId")
        out.println("client_secret: $secret")
        out.println("Store the client secret now: it is printed once and cannot be retrieved later.")
        return EXIT_SUCCESS
    }

    private suspend fun handleList(
        flags: Map<String, String>,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        if (flags.isNotEmpty()) {
            err.println("Error: 'list' does not accept options (got ${flags.keys.joinToString(", ")}).")
            return printUsage(err)
        }
        val clients = clientRepository.listAllClients()
        if (clients.isEmpty()) {
            out.println("No MCP clients registered.")
            return EXIT_SUCCESS
        }
        out.println("client_id | user_id | client_name | created_at | updated_at")
        for (client in clients) {
            out.println(
                "${client.clientId} | ${client.userId} | ${client.clientName} | " +
                    "${formatTimestamp(client.createdAt)} | ${formatTimestamp(client.updatedAt)}",
            )
        }
        return EXIT_SUCCESS
    }

    private suspend fun handleResetSecret(
        flags: Map<String, String>,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        val clientId = flags["--client-id"]
        if (clientId.isNullOrBlank()) {
            err.println("Error: --client-id is required and must not be blank.")
            return printUsage(err)
        }
        if (clientRepository.findByClientId(clientId) == null) {
            err.println("Error: no MCP client found for client_id '$clientId'.")
            return EXIT_FAILURE
        }

        val secret = generateSecret()
        val salt = generateSalt()
        val updated =
            clientRepository.updateSecret(
                clientId = clientId,
                newHash = McpOAuthSecurity.hashSecret(secret, salt),
                newSalt = salt,
                updatedAt = System.currentTimeMillis(),
            )
        if (!updated) {
            err.println("Error: failed to reset the secret for client_id '$clientId'.")
            return EXIT_FAILURE
        }

        val revoker = tokenRevoker
        if (revoker != null) {
            runCatching { revoker(clientId) }
                .onFailure { err.println("Warning: secret reset but token revocation failed: ${it.message}") }
        }

        out.println("MCP client secret reset for client_id '$clientId'.")
        out.println("client_id: $clientId")
        out.println("client_secret: $secret")
        out.println("Store the new client secret now: previous secrets and tokens are revoked.")
        return EXIT_SUCCESS
    }

    private suspend fun handleRevoke(
        flags: Map<String, String>,
        out: PrintStream,
        err: PrintStream,
    ): Int {
        val clientId = flags["--client-id"]
        if (clientId.isNullOrBlank()) {
            err.println("Error: --client-id is required and must not be blank.")
            return printUsage(err)
        }
        if (clientRepository.findByClientId(clientId) == null) {
            err.println("Error: no MCP client found for client_id '$clientId'.")
            return EXIT_FAILURE
        }
        if (!clientRepository.deleteClient(clientId)) {
            err.println("Error: failed to revoke client_id '$clientId'.")
            return EXIT_FAILURE
        }

        val revoker = tokenRevoker
        if (revoker != null) {
            runCatching { revoker(clientId) }
                .onFailure { err.println("Warning: client revoked but token revocation failed: ${it.message}") }
        }

        out.println("MCP client '$clientId' revoked. Its credentials and tokens are no longer valid.")
        return EXIT_SUCCESS
    }

    private fun parseFlags(args: List<String>): Map<String, String> {
        val flags = linkedMapOf<String, String>()
        var index = 0
        while (index < args.size) {
            val flag = args[index]
            if (!flag.startsWith("--")) {
                throw CliUsageException("unexpected positional argument '$flag'")
            }
            if (flag in flags) {
                throw CliUsageException("duplicate flag '$flag'")
            }
            val value = args.getOrNull(index + 1)
            if (value == null || value.startsWith("--")) {
                throw CliUsageException("flag '$flag' requires a value")
            }
            flags[flag] = value
            index += 2
        }
        return flags
    }

    private fun printUsage(err: PrintStream): Int {
        err.println(
            """
            Usage:
              mcp-server client create --user-id <id> --name <name>
              mcp-server client list
              mcp-server client reset-secret --client-id <id>
              mcp-server client revoke --client-id <id>
            """.trimIndent(),
        )
        return EXIT_USAGE
    }

    private fun generateClientId(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return "luna_cli_" + urlEncoder.encodeToString(bytes)
    }

    private fun generateSecret(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return urlEncoder.encodeToString(bytes)
    }

    private fun generateSalt(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return urlEncoder.encodeToString(bytes)
    }

    private fun formatTimestamp(epochMillis: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMillis))

    private class CliUsageException(
        message: String,
    ) : IllegalArgumentException(message)

    companion object {
        const val EXIT_SUCCESS = 0
        const val EXIT_FAILURE = 1
        const val EXIT_USAGE = 2

        /** Mirrors `mcp_clients.user_id` varchar width in `:libs:mcp-data`. */
        const val MAX_USER_ID_LENGTH = 128

        /** Mirrors `mcp_clients.client_name` varchar width in `:libs:mcp-data`. */
        const val MAX_CLIENT_NAME_LENGTH = 64
    }
}
