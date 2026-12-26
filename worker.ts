import {
  healthRoute,
  realtimeSessionRoute,
  realtimeTokenRoute,
  type WorkerEnv,
} from "./server/realtime-token";

const JSON_HEADERS = {
  "Content-Type": "application/json",
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
};

export default {
  async fetch(request: Request, env: WorkerEnv): Promise<Response> {
    const url = new URL(request.url);

    if (url.pathname === "/api/health") {
      if (request.method !== "GET" && request.method !== "HEAD") {
        return new Response(JSON.stringify({ error: "Method not allowed." }), {
          status: 405,
          headers: { ...JSON_HEADERS, Allow: "GET, HEAD" },
        });
      }
      return healthRoute(env);
    }

    if (url.pathname === "/api/realtime-session") {
      return realtimeSessionRoute(request, env);
    }

    if (url.pathname === "/api/realtime-token") {
      return realtimeTokenRoute(request, env);
    }

    if (url.pathname === "/.well-known/emerence-revision.json") {
      return env.REVISION_SHA
        ? new Response(JSON.stringify({ commitSha: env.REVISION_SHA }), {
            status: 200,
            headers: JSON_HEADERS,
          })
        : new Response(JSON.stringify({ error: "Revision unavailable" }), {
            status: 503,
            headers: JSON_HEADERS,
          });
    }

    if (env.ASSETS) {
      return env.ASSETS.fetch(request);
    }

    return new Response("Not found", { status: 404 });
  },
};
