# /// script
# requires-python = ">=3.11"
# dependencies = ["mcp>=1.12,<2", "ollama>=0.5,<1"]
# ///
"""Interactive Ollama chat with the local Reachy Mini MCP server."""

import asyncio
import os
import sys

from mcp import ClientSession, types
from mcp.client.streamable_http import streamablehttp_client
from ollama import AsyncClient

MCP_URL = "http://127.0.0.1:8080/mcp"
MODEL = os.getenv("OLLAMA_MODEL", "gemma4:e4b")


async def chat(session, client, tools, history):
    for _ in range(8):
        reply = await client.chat(model=MODEL, messages=history, tools=tools)
        message = reply.message
        history.append(message)
        if not message.tool_calls:
            print(f"Reachy> {message.content}")
            return

        for call in message.tool_calls:
            name = call.function.name
            args = call.function.arguments
            print(f"  {name}({args})", flush=True)
            result = await session.call_tool(name, arguments=args)
            text = []
            images = []
            for item in result.content:
                if isinstance(item, types.TextContent):
                    text.append(item.text)
                elif isinstance(item, types.ImageContent):
                    images.append(item.data)
            history.append({
                "role": "tool",
                "tool_name": name,
                "content": ("Error: " if result.isError else "") + "\n".join(text),
                "images": images,
            })
    raise RuntimeError("Too many consecutive tool calls")


async def main():
    client = AsyncClient(host="http://127.0.0.1:11434")
    history = [{
        "role": "system",
        "content": (
            "Use list_recorded_moves for questions about available emotions and dances. "
            "Use operate_robot for all robot actions and live state. Only move the robot when "
            "the user explicitly asks for movement. For recordings, use play_recorded_move "
            "with the exact move_name from the catalog. Never guess or substitute another name. "
            "If the requested name is unavailable, explain that and ask the user to choose. "
            "Use tool_name for one operation and commands for a sequence. Report errors honestly."
        ),
    }]
    async with streamablehttp_client(MCP_URL) as (read, write, _):
        async with ClientSession(read, write) as session:
            await session.initialize()
            tools = [
                {"type": "function", "function": {
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": tool.inputSchema,
                }}
                for tool in (await session.list_tools()).tools
            ]
            print(f"{MODEL} connected to {MCP_URL}. Type /exit to quit.")
            while True:
                try:
                    prompt = await asyncio.to_thread(input, "You> ")
                except EOFError:
                    return
                if prompt.strip() in {"/exit", "/quit"}:
                    return
                if prompt.strip():
                    history.append({"role": "user", "content": prompt})
                    await chat(session, client, tools, history)


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
