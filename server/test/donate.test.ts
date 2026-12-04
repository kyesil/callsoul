import { describe, expect, it } from "vitest";
import { DONATE_URL, GET } from "../api/donate.js";

describe("donate", () => {
  it("sends the app and the site on to the support page", () => {
    for (const from of ["app", "site", "elsewhere", ""]) {
      const response = GET(new Request(`https://callsoul.yesil.dev/donate?from=${from}`));
      expect(response.status).toBe(302);
      expect(response.headers.get("location")).toBe(DONATE_URL);
    }
  });
});
