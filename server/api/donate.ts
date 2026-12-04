/** Where the support page lives. */
export const DONATE_URL = "https://kreosus.com/yesil/";

/** The places that link here, so the log can say which one people came from. */
const SOURCES = new Set(["app", "site"]);

/**
 * /donate, linked from the app's About section (?from=app) and the website (?from=site): it notes
 * where the visit came from, nothing else, and sends the visitor on to the support page.
 */
export const GET = (request: Request) => {
  const from = new URL(request.url).searchParams.get("from") ?? "";
  console.log(`donate from=${SOURCES.has(from) ? from : "other"}`);
  return new Response(null, { status: 302, headers: { location: DONATE_URL, "cache-control": "no-store" } });
};
