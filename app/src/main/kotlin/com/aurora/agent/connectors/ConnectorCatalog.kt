package com.aurora.agent.connectors

internal val mcpConnectors: List<ConnectorDef> = listOf(
    mcp(
        id = "github-mcp", name = "GitHub (MCP)", icon = "GH", color = 0xFF24292F,
        url = "https://api.githubcopilot.com/mcp/",
        tagline = "GitHub's official MCP server",
        description = "GitHub's hosted MCP server with ready-made tools for repositories, issues, pull requests, Actions, code scanning and more.",
        capabilities = listOf("Repository, issue and PR tools", "Actions and code security tools", "Search across GitHub"),
        auths = listOf(token(setup = "github.com → Settings → Developer settings → Personal access tokens → generate a token with the permissions you want.", label = "Personal access token")),
        docs = "https://github.com/github/github-mcp-server",
    ),
    mcp(
        id = "notion-mcp", name = "Notion (MCP)", icon = "N", color = 0xFF191919,
        url = "https://mcp.notion.com/mcp",
        tagline = "Notion's hosted MCP server, sign in with Notion",
        description = "Notion's official MCP server: search, read and edit pages and databases across your workspace. Signs in with your Notion account, no integration setup.",
        capabilities = listOf("Search the workspace", "Read and create pages", "Query and update databases"),
        auths = listOf(mcpSignIn("Sign in with Notion")),
        docs = "https://developers.notion.com/docs/mcp",
    ),
    mcp(
        id = "linear-mcp", name = "Linear (MCP)", icon = "Li", color = 0xFF5E6AD2,
        url = "https://mcp.linear.app/mcp",
        tagline = "Linear's hosted MCP server",
        description = "Find, create and update Linear issues, projects and comments with Linear's official MCP tools.",
        capabilities = listOf("Find and create issues", "Update status and assignees", "Projects and comments"),
        auths = listOf(mcpSignIn("Sign in with Linear"), token(setup = "Linear → Settings → Security & access → Personal API keys.", label = "API key")),
        docs = "https://linear.app/docs/mcp",
    ),
    mcp(
        id = "sentry-mcp", name = "Sentry (MCP)", icon = "Se", color = 0xFF362D59,
        url = "https://mcp.sentry.dev/mcp",
        tagline = "Sentry's hosted MCP server",
        description = "Investigate errors with Sentry's official MCP tools: issues, events, traces, releases and Seer analysis.",
        capabilities = listOf("Search issues and events", "Read stack traces", "Seer root-cause analysis"),
        auths = listOf(mcpSignIn("Sign in with Sentry")),
        docs = "https://docs.sentry.io/product/sentry-mcp/",
    ),
    mcp(
        id = "atlassian-mcp", name = "Atlassian (MCP)", icon = "At", color = 0xFF0052CC,
        url = "https://mcp.atlassian.com/v1/mcp",
        tagline = "Jira and Confluence via Atlassian's MCP server",
        description = "Atlassian's remote MCP server for Jira and Confluence: search, summarize, create and update issues and pages.",
        capabilities = listOf("Search Jira and Confluence", "Create and update issues", "Create and edit pages"),
        auths = listOf(mcpSignIn("Sign in with Atlassian")),
        docs = "https://support.atlassian.com/rovo/docs/getting-started-with-the-atlassian-remote-mcp-server/",
    ),
    mcp(
        id = "stripe-mcp", name = "Stripe (MCP)", icon = "St", color = 0xFF635BFF,
        url = "https://mcp.stripe.com",
        tagline = "Stripe's MCP server",
        description = "Stripe's official MCP tools for customers, payments, products, invoices, refunds and the Stripe docs.",
        capabilities = listOf("Customers, products and prices", "Invoices, payment links and refunds", "Search Stripe docs"),
        auths = listOf(token(setup = "dashboard.stripe.com/apikeys → Create restricted key (recommended).", label = "Restricted API key"), mcpSignIn("Sign in with Stripe")),
        docs = "https://docs.stripe.com/mcp",
    ),
    mcp(
        id = "vercel-mcp", name = "Vercel (MCP)", icon = "▲", color = 0xFF000000,
        url = "https://mcp.vercel.com",
        tagline = "Vercel's hosted MCP server",
        description = "Vercel's official MCP server: projects, deployments, build logs and Vercel docs.",
        capabilities = listOf("Projects and deployments", "Build and runtime logs", "Search Vercel docs"),
        auths = listOf(mcpSignIn("Sign in with Vercel")),
        docs = "https://vercel.com/docs/mcp/vercel-mcp",
    ),
    mcp(
        id = "supabase-mcp", name = "Supabase (MCP)", icon = "Sb", color = 0xFF3ECF8E,
        url = "https://mcp.supabase.com/mcp",
        tagline = "Supabase's hosted MCP server",
        description = "Manage Supabase projects with the official MCP tools: run SQL, apply migrations, read logs, manage edge functions and branches.",
        capabilities = listOf("Run SQL and list tables", "Apply migrations", "Logs, advisors and edge functions"),
        auths = listOf(mcpSignIn("Sign in with Supabase"), token(setup = "supabase.com/dashboard/account/tokens → Generate new token.", label = "Personal access token")),
        docs = "https://supabase.com/docs/guides/getting-started/mcp",
    ),
    mcp(
        id = "neon-mcp", name = "Neon (MCP)", icon = "Ne", color = 0xFF00E599,
        url = "https://mcp.neon.tech/mcp",
        tagline = "Neon's hosted MCP server",
        description = "Create Neon projects and branches and run SQL through Neon's MCP server.",
        capabilities = listOf("Projects and branches", "Run SQL", "Schema migrations"),
        auths = listOf(mcpSignIn("Sign in with Neon"), token(setup = "console.neon.tech → Account settings → API keys.", label = "API key")),
        docs = "https://neon.com/docs/ai/neon-mcp-server",
    ),
    mcp(
        id = "huggingface-mcp", name = "Hugging Face (MCP)", icon = "HF", color = 0xFFFFD21E,
        url = "https://huggingface.co/mcp",
        tagline = "Models, datasets, papers and Spaces tools",
        description = "Hugging Face's MCP server: search models, datasets, papers and docs, and use Gradio Spaces as tools.",
        capabilities = listOf("Search models, datasets and papers", "Search HF docs", "Run Spaces you add as tools"),
        auths = listOf(token(setup = "Optional: huggingface.co/settings/tokens (Read) for higher limits and your MCP settings.", label = "Access token (optional)", optional = true)),
        docs = "https://huggingface.co/settings/mcp",
    ),
    mcp(
        id = "deepwiki-mcp", name = "DeepWiki", icon = "DW", color = 0xFF0E7C86,
        url = "https://mcp.deepwiki.com/mcp",
        tagline = "Ask questions about any public GitHub repo",
        description = "Documentation and Q&A for public GitHub repositories, generated by Devin's DeepWiki. No account needed.",
        capabilities = listOf("Read a repo's wiki structure and pages", "Ask questions about a repository"),
        auths = listOf(NO_AUTH),
        docs = "https://docs.devin.ai/work-with-devin/deepwiki-mcp",
    ),
    mcp(
        id = "context7-mcp", name = "Context7", icon = "C7", color = 0xFF059669,
        url = "https://mcp.context7.com/mcp",
        tagline = "Up-to-date library documentation",
        description = "Current, version-specific docs and code examples for thousands of libraries, so code uses today's APIs.",
        capabilities = listOf("Resolve a library", "Fetch its current docs and examples"),
        auths = listOf(token(setup = "Optional: context7.com/dashboard → API key for higher limits.", label = "API key (optional)", header = "CONTEXT7_API_KEY", prefix = "", optional = true)),
        docs = "https://github.com/upstash/context7",
    ),
    mcp(
        id = "mslearn-mcp", name = "Microsoft Learn", icon = "ML", color = 0xFF0078D4,
        url = "https://learn.microsoft.com/api/mcp",
        tagline = "Official Microsoft documentation",
        description = "Search and read official Microsoft and Azure documentation and code samples. No account needed.",
        capabilities = listOf("Search Microsoft docs", "Fetch full articles", "Code samples"),
        auths = listOf(NO_AUTH),
        docs = "https://learn.microsoft.com/training/support/mcp",
    ),
    mcp(
        id = "cloudflare-docs-mcp", name = "Cloudflare Docs", icon = "CF", color = 0xFFF38020,
        url = "https://docs.mcp.cloudflare.com/mcp",
        tagline = "Search Cloudflare's documentation",
        description = "Cloudflare's documentation server: search docs for Workers, Pages, R2, D1 and everything else. No account needed.",
        capabilities = listOf("Search Cloudflare docs"),
        auths = listOf(NO_AUTH),
        docs = "https://github.com/cloudflare/mcp-server-cloudflare",
    ),
    mcp(
        id = "exa-mcp", name = "Exa Search (MCP)", icon = "Ex", color = 0xFF1F40ED,
        url = "https://mcp.exa.ai/mcp",
        tagline = "Web and code search for agents",
        description = "Exa's hosted MCP server: web search, company research, crawling and code-context search.",
        capabilities = listOf("Web search", "Code context search", "Crawl pages"),
        auths = listOf(queryKey("exaApiKey", setup = "Optional: dashboard.exa.ai → API Keys.", label = "API key (optional)", optional = true)),
        docs = "https://docs.exa.ai/reference/exa-mcp",
    ),
    mcp(
        id = "tavily-mcp", name = "Tavily (MCP)", icon = "Tv", color = 0xFF2E5BFF,
        url = "https://mcp.tavily.com/mcp/",
        tagline = "Search, extract and crawl",
        description = "Tavily's hosted MCP server with search, extract, map and crawl tools.",
        capabilities = listOf("Web search", "Extract and crawl pages"),
        auths = listOf(queryKey("tavilyApiKey", setup = "app.tavily.com → API Keys.")),
        docs = "https://docs.tavily.com/documentation/mcp",
    ),
    mcp(
        id = "apify-mcp", name = "Apify (MCP)", icon = "Ap", color = 0xFF97D700,
        url = "https://mcp.apify.com",
        tagline = "Thousands of scrapers as tools",
        description = "Use Apify Actors (Google Maps, Instagram, TikTok, website crawlers…) as tools through Apify's MCP server.",
        capabilities = listOf("Search and run Actors", "Read results"),
        auths = listOf(token(setup = "console.apify.com → Settings → API & Integrations → Personal API token.", label = "API token")),
        docs = "https://docs.apify.com/platform/integrations/mcp",
    ),
    mcp(
        id = "rube-mcp", name = "Rube / Composio Connect", icon = "Ru", color = 0xFF6D28D9,
        url = "https://connect.composio.dev/mcp",
        tagline = "One sign-in: Gmail, Drive, Calendar, Slack, GitHub, Notion and 500+ more",
        description = "Composio's Rube MCP server. Sign in once in your browser; then connect each app (Gmail, Google Drive, " +
            "Calendar, Sheets, Outlook, Slack, GitHub, Notion, Linear, Jira…) with its normal sign-in page the first time the AI needs it. " +
            "No developer accounts or tokens needed.",
        capabilities = listOf("Gmail, Google Drive, Calendar, Sheets, Docs", "Outlook, Teams, OneDrive", "Slack, Discord, GitHub, Notion, Linear and 500+ more"),
        auths = listOf(mcpSignIn("Sign in with Rube")),
        docs = "https://docs.composio.dev/docs/composio-connect",
    ),
    mcp(
        id = "zapier-oauth", name = "Zapier", icon = "Z", color = 0xFFFF4F00,
        url = "https://mcp.zapier.com/api/v1/connect",
        tagline = "One sign-in: 8,000+ apps through Zapier",
        description = "Sign in to Zapier in your browser and pick the actions the AI may use (Gmail, Google Sheets, Calendar, Slack, " +
            "HubSpot, Trello and 8,000+ other apps). Each app connects with its normal sign-in inside Zapier. No tokens to copy.",
        capabilities = listOf("Any action you enable in Zapier", "Google, Microsoft, Slack, CRM and thousands more"),
        auths = listOf(mcpSignIn("Sign in with Zapier")),
        docs = "https://docs.zapier.com/mcp/get-started/connect",
    ),
    mcp(
        id = "zapier-mcp", name = "Zapier (server URL)", icon = "Z", color = 0xFFFF4F00,
        url = "{url}",
        tagline = "8,000+ apps through your Zapier MCP server",
        description = "Your personal Zapier MCP server: every action you enable there (Gmail, Sheets, Slack, HubSpot, Trello… 8,000+ apps) " +
            "becomes a tool here. The server URL is stored encrypted.",
        capabilities = listOf("Any action you enable in Zapier MCP", "Thousands of apps without separate setup"),
        auths = listOf(
            AuthSpec(
                label = "Server URL",
                fields = listOf(Field("url", "Zapier MCP server URL", "https://mcp.zapier.com/api/mcp/s/…/mcp")),
                setup = "mcp.zapier.com → New MCP server → add the actions you want → Connect → copy the Streamable HTTP server URL.",
            ),
        ),
        docs = "https://zapier.com/mcp",
    ),
    mcp(
        id = "semgrep-mcp", name = "Semgrep", icon = "Sg", color = 0xFF1B2F3A,
        url = "https://mcp.semgrep.ai/mcp",
        tagline = "Scan code for security issues",
        description = "Semgrep's MCP server: scan code snippets for vulnerabilities and bugs and write custom rules.",
        capabilities = listOf("Security scan code", "Explain findings", "Write Semgrep rules"),
        auths = listOf(NO_AUTH),
        docs = "https://github.com/semgrep/mcp",
    ),
)

/** Every built-in connector, plus helpers to find them. */
object ConnectorCatalog {
    val all: List<ConnectorDef> by lazy {
        (
            devConnectors + googleConnectors + microsoftConnectors + fileConnectors + commsConnectors + taskConnectors +
                calendarConnectors + designConnectors + dataConnectors + aiConnectors + financeConnectors + crmConnectors +
                socialConnectors + funConnectors + healthConnectors + homeConnectors + mcpConnectors
            ).distinctBy { it.id }
    }

    private val byId: Map<String, ConnectorDef> by lazy { all.associateBy { it.id } }

    fun get(id: String): ConnectorDef? = byId[id]

    /** Finds a connector by id, exact name, or a close match ("google drive", "gdrive", "Drive"). */
    fun find(query: String): ConnectorDef? {
        val q = norm(query)
        if (q.isEmpty()) return null
        get(query.trim().lowercase())?.let { return it }
        all.firstOrNull { norm(it.id) == q || norm(it.name) == q }?.let { return it }
        all.firstOrNull { norm(it.name).startsWith(q) || norm(it.id).startsWith(q) }?.let { return it }
        return all.firstOrNull { norm(it.name).contains(q) }
    }

    fun search(query: String, category: Category? = null): List<ConnectorDef> {
        val q = query.trim().lowercase()
        return all.filter { d ->
            (category == null || d.category == category) &&
                (
                    q.isEmpty() || d.name.lowercase().contains(q) || d.id.contains(q) ||
                        d.tagline.lowercase().contains(q) || d.description.lowercase().contains(q) ||
                        d.category.label.lowercase().contains(q)
                    )
        }.sortedWith(compareBy({ !it.name.lowercase().startsWith(q) }, { it.name.lowercase() }))
    }

    private fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    /** Custom auth options, shared by the "Add custom connector" form and connector_install. */
    enum class CustomAuth(val label: String) {
        NONE("None"), BEARER("Bearer token"), HEADER("Header key"), QUERY("Query key"), BASIC("Username + password"), OAUTH("OAuth sign-in"),
    }

    /** A custom remote MCP server or REST API. */
    fun custom(
        mcp: Boolean,
        name: String,
        url: String,
        description: String,
        auth: CustomAuth,
        authName: String = "",
        apiHint: String = "",
        graphql: Boolean = false,
    ): ConnectorDef {
        val spec: AuthSpec? = when (auth) {
            CustomAuth.NONE -> null
            CustomAuth.BEARER -> AuthSpec("Bearer token", listOf(Field("token", "Token")), headers = mapOf("Authorization" to "Bearer {token}"), setup = "Paste the token.")
            CustomAuth.HEADER -> AuthSpec("API key", listOf(Field("token", "Key")), headers = mapOf(authName.ifBlank { "X-API-Key" } to "{token}"), setup = "Paste the key.")
            CustomAuth.QUERY -> AuthSpec("API key", listOf(Field("token", "Key")), query = mapOf(authName.ifBlank { "api_key" } to "{token}"), setup = "Paste the key.")
            CustomAuth.BASIC -> AuthSpec(
                "Username + password", listOf(Field("user", "Username", secret = false), Field("pass", "Password")),
                headers = mapOf("Authorization" to "Basic {basic}"), basicUser = "{user}", basicPass = "{pass}", setup = "Enter the credentials.",
            )
            CustomAuth.OAUTH -> mcpSignIn()
        }
        val clean = name.trim().ifBlank { Net.hostOf(url) ?: "Custom" }
        return ConnectorDef(
            id = "custom-" + com.aurora.agent.model.newId().take(8),
            name = clean,
            category = Category.CUSTOM,
            icon = clean.filter { it.isLetterOrDigit() }.take(2).ifBlank { "C" },
            color = 0xFF8B5CFF,
            tagline = description.trim().lineSequence().firstOrNull()?.take(80)?.ifBlank { null } ?: if (mcp) "Custom MCP server" else "Custom API",
            description = description.trim(),
            capabilities = emptyList(),
            kind = if (mcp) ConnectorKind.MCP else ConnectorKind.REST,
            baseUrl = url.trim().trimEnd('/'),
            auths = listOfNotNull(spec),
            apiHint = apiHint.trim(),
            graphql = if (graphql && !mcp) listOf("^/?$", "/graphql$") else emptyList(),
            custom = true,
        )
    }
}
