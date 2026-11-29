package dev.cogito.link;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * What the link needs from the game. The link itself knows nothing about Minecraft, so it can be tried against a test
 * server outside the game. Every method may be called from a link thread, never from the client thread.
 */
public interface LinkHost {
    /**
     * Who this instance is and what it is doing, for the initialize result: name, minecraft, scopes (observe, and goals
     * and chat when the person allows them), events, and a summary {control, human_locked, phase, player_name, world,
     * goals, ended}. May wait on the client thread.
     */
    JsonObject describe();

    /** The text MCP calls instructions: how to use this game through the tools. */
    String instructions();

    /** The tools this connection may use, as MCP tool definitions. */
    JsonArray tools();

    /**
     * Runs one tool and returns an MCP CallToolResult. Runs on a request thread. A read-only call's thread is interrupted
     * when the call is cancelled, passes its deadline or the connection drops; set_goal, amend_goal and cancel are never
     * interrupted once started. An exception thrown here becomes a JSON-RPC error (-32603), or no reply when the call
     * was cancelled.
     */
    JsonObject callTool(String name, JsonObject arguments);

    /**
     * Shows a line to the person in the game, never to the server. It appears in the chat area, so screenshots, the
     * agent's own included, can show it.
     */
    void notifyPerson(String text);

    /** A server is ready for events: a good moment for a fresh status. */
    void onReady();

    /** The connection changed state, for the settings screen and the overlay. */
    void onStatus(LinkClient.Status status);
}
