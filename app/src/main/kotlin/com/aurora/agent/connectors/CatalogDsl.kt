package com.aurora.agent.connectors

/** Small builders that keep the catalog readable. */

internal fun rest(
    id: String,
    name: String,
    category: Category,
    icon: String,
    color: Long,
    baseUrl: String,
    tagline: String,
    description: String,
    capabilities: List<String>,
    auths: List<AuthSpec>,
    hint: String = "",
    docs: String = "",
    test: String? = null,
    config: List<Field> = emptyList(),
    headers: Map<String, String> = emptyMap(),
    readPost: List<String> = emptyList(),
    graphql: List<String> = emptyList(),
    extraHosts: List<String> = emptyList(),
) = ConnectorDef(
    id = id, name = name, category = category, icon = icon, color = color,
    tagline = tagline, description = description, capabilities = capabilities,
    kind = ConnectorKind.REST, baseUrl = baseUrl, auths = auths, config = config,
    apiHint = hint, docsUrl = docs, readPost = readPost, graphql = graphql,
    headers = headers, extraHosts = extraHosts, testPath = test,
)

internal fun mcp(
    id: String,
    name: String,
    icon: String,
    color: Long,
    url: String,
    tagline: String,
    description: String,
    capabilities: List<String>,
    auths: List<AuthSpec>,
    docs: String = "",
    hint: String = "",
    category: Category = Category.MCP,
) = ConnectorDef(
    id = id, name = name, category = category, icon = icon, color = color,
    tagline = tagline, description = description, capabilities = capabilities,
    kind = ConnectorKind.MCP, baseUrl = url, auths = auths, apiHint = hint, docsUrl = docs,
)

/** A token sent in a header, "Authorization: Bearer <token>" by default. */
internal fun token(
    setup: String,
    label: String = "API token",
    header: String = "Authorization",
    prefix: String = "Bearer ",
    hint: String = "",
    optional: Boolean = false,
    extra: List<Field> = emptyList(),
    extraHeaders: Map<String, String> = emptyMap(),
) = AuthSpec(
    label = label,
    fields = listOf(Field("token", label, hint, optional = optional)) + extra,
    headers = mapOf(header to "$prefix{token}") + extraHeaders,
    setup = setup,
)

/** A key sent as a query parameter. */
internal fun queryKey(param: String, setup: String, label: String = "API key", optional: Boolean = false) = AuthSpec(
    label = label,
    fields = listOf(Field("key", label, optional = optional)),
    query = mapOf(param to "{key}"),
    setup = setup,
)

/** HTTP Basic auth from two fields. */
internal fun basic(
    setup: String,
    userLabel: String,
    passLabel: String,
    userSecret: Boolean = false,
    user: String = "{user}",
    pass: String = "{pass}",
    label: String = "$userLabel + $passLabel",
) = AuthSpec(
    label = label,
    // Only the fields the templates use: some services fix one half ("api", "X", "api_token").
    fields = listOf(Field("user", userLabel, secret = userSecret), Field("pass", passLabel))
        .filter { f -> f.key in placeholders(user) || f.key in placeholders(pass) },
    headers = mapOf("Authorization" to "Basic {basic}"),
    basicUser = user,
    basicPass = pass,
    setup = setup,
)

internal val NO_AUTH = AuthSpec(label = "No sign-in needed")

/** OAuth with the user's own app registration. */
internal fun oauth(
    authorize: String,
    tokenUrl: String,
    scopes: List<String>,
    setup: String,
    label: String = "Sign in (OAuth)",
    extra: Map<String, String> = emptyMap(),
    group: String? = null,
    usesSecret: Boolean = true,
    basicClient: Boolean = false,
    loopbackHost: String = "127.0.0.1",
    separator: String = " ",
    console: String = "",
    extraHeaders: Map<String, String> = emptyMap(),
) = AuthSpec(
    label = label,
    headers = mapOf("Authorization" to "Bearer {access_token}") + extraHeaders,
    oauth = OAuthSpec(
        authorizeUrl = authorize, tokenUrl = tokenUrl, scopes = scopes, extraParams = extra,
        group = group, usesSecret = usesSecret, basicClientAuth = basicClient,
        loopbackHost = loopbackHost, scopeSeparator = separator, consoleUrl = console,
    ),
    setup = setup,
)

/** MCP authorization: discovery and dynamic client registration, nothing to configure. */
internal fun mcpSignIn(label: String = "Sign in") = AuthSpec(
    label = label,
    headers = mapOf("Authorization" to "Bearer {access_token}"),
    oauth = OAuthSpec(discover = true),
    setup = "Tap Sign in. Aurora registers itself with the server and opens the sign-in page in your browser; " +
        "approve access there and come back.",
)

private const val GOOGLE_SETUP =
    "One-time setup, shared by every Google connector:\n" +
        "1. Open console.cloud.google.com and create a project.\n" +
        "2. APIs & Services → Library: enable the API this connector uses (named in its description).\n" +
        "3. OAuth consent screen: User type External, add your own Google account under Test users.\n" +
        "4. Credentials → Create credentials → OAuth client ID → Application type \"Desktop app\".\n" +
        "5. Paste the client ID and client secret below and tap Sign in.\n" +
        "While the app is in Testing, Google ends the sign-in after 7 days; publish it (no review needed for personal use) to keep it."

internal fun google(vararg scopes: String) = oauth(
    authorize = "https://accounts.google.com/o/oauth2/v2/auth",
    tokenUrl = "https://oauth2.googleapis.com/token",
    scopes = scopes.map { if (it.startsWith("https://") || it == "openid" || it == "email" || it == "profile") it else "https://www.googleapis.com/auth/$it" },
    setup = GOOGLE_SETUP,
    label = "Google sign-in",
    extra = mapOf("access_type" to "offline", "prompt" to "consent"),
    group = "google",
    usesSecret = true,
    console = "https://console.cloud.google.com/apis/credentials",
)

private const val MICROSOFT_SETUP =
    "One-time setup, shared by every Microsoft connector:\n" +
        "1. Open entra.microsoft.com → App registrations → New registration.\n" +
        "2. Supported account types: \"Accounts in any organizational directory and personal Microsoft accounts\".\n" +
        "3. Redirect URI: platform \"Public client/native (mobile & desktop)\", value http://localhost:47863/callback\n" +
        "4. Authentication → Allow public client flows: Yes.\n" +
        "5. Copy the Application (client) ID below and tap Sign in. No secret is needed."

internal fun microsoft(vararg scopes: String) = oauth(
    authorize = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
    tokenUrl = "https://login.microsoftonline.com/common/oauth2/v2.0/token",
    scopes = scopes.toList() + listOf("offline_access", "User.Read"),
    setup = MICROSOFT_SETUP,
    label = "Microsoft sign-in",
    group = "microsoft",
    usesSecret = false,
    loopbackHost = "localhost",
    console = "https://entra.microsoft.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade",
)

/** Field for a self-hosted or per-account address used in the base URL. */
internal fun hostField(key: String = "host", label: String = "Server address", hint: String, default: String = "") =
    Field(key, label, hint, secret = false, default = default)
