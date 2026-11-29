package dev.cogito.agent;

/** Who asked for a change to the goals: the person in chat, a local MCP client, or the server at the other end of the link. */
public enum Caller {
    PERSON("person"),
    MCP("mcp"),
    LINK("link");

    /** As it appears in goal_end's "by". */
    public final String id;

    Caller(String id) {
        this.id = id;
    }

    /** What Goal.source says for a goal this caller set: the same as by. Older files say "external" for MCP's goals. */
    String goalSource() {
        return id;
    }
}
