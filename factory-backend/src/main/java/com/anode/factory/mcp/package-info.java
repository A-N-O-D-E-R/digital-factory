/**
 * The factory as an MCP server (streamable HTTP, JSON answers, no session) at {@code /mcp}: read tools over work
 * orders, runs, settings and the factory's state, and one write (retry), for MCP clients with an admin-issued token.
 */
@org.springframework.modulith.ApplicationModule
package com.anode.factory.mcp;
