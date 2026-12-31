import { chromium } from "playwright-core";
import assert from "node:assert/strict";
const browser = await chromium.launch({
  channel: process.env.CHROME_CHANNEL || "chrome",
});
const page = await browser.newPage({ viewport: { width: 1366, height: 920 } });
page.setDefaultTimeout(10000);
const errors = [];
page.on("pageerror", () => errors.push("Page error"));
page.on("console", (msg) => {
  if (msg.type() === "error") errors.push("Browser error");
});
const click = (name) => page.getByRole("button", { name, exact: true }).click();
const link = (name) => page.getByRole("link", { name, exact: true }).click();
const shot = (name) =>
  page.screenshot({ path: "test-results/" + name + ".png", fullPage: true });
const id = "orders-" + Date.now();
async function add(name, depends) {
  await page.getByLabel("New task ID").fill(name);
  await click("Add task");
  if (depends)
    await page.getByRole("checkbox", { name: depends, exact: true }).check();
}
const demo = process.env.FLOWGRID_DEMO === "1";
const origin = demo ? "http://127.0.0.1:35173" : "http://127.0.0.1:5173";
async function signIn(tenant) {
  const password =
    process.env["FLOWGRID_" + tenant.toUpperCase() + "_ADMIN_PASSWORD"];
  if (!password) throw new Error("Load the local environment first");
  await page
    .locator("main")
    .getByRole("button", { name: "Sign in", exact: true })
    .click();
  await page.locator("#username").waitFor();
  const auth = new URL(page.url());
  assert.equal(auth.origin, demo ? "http://127.0.0.1:38180" : "http://127.0.0.1:8180");
  assert.equal(auth.searchParams.get("code_challenge_method"), "S256");
  await page.locator("#username").fill(tenant + "-admin");
  await page.locator("#password").fill(password);
  await page.locator("#kc-login").click();
  await page.getByText(tenant + "-admin", { exact: true }).waitFor();
}
try {
  await page.goto(origin + "/");
  await signIn("north");
  assert.equal(
    await page.evaluate(() =>
      [localStorage, sessionStorage].some((storage) =>
        Object.values(storage).some(
          (value) => typeof value === "string" && value.includes("eyJ"),
        ),
      ),
    ),
    false,
  );
  await link("New workflow");
  await page.getByLabel("Workflow ID").fill(id);
  await page.getByLabel("Workflow name").fill("Order pipeline");
  await add("validate");
  await add("payment", "validate");
  await add("invoice", "payment");
  await click("Register workflow");
  await page.waitForURL("**/" + id + "/versions/1");
  await link("New version");
  await add("notification", "payment");
  await page.locator(".react-flow__edge").nth(2).waitFor({ state: "attached" });
  await shot("editor");
  await click("Create version");
  await page.waitForURL("**/" + id + "/versions/2");
  await page.getByText("v1 · Order pipeline").waitFor();
  await click("Run workflow");
  await page.getByRole("checkbox", { name: /Customize retry/ }).check();
  await page.getByLabel("Initial delay (ms)").fill("4000");
  await page.getByLabel("Jitter").fill("0");
  await click("Start execution");
  await page.waitForURL("**/executions/*");
  await page.locator("td .RETRY_WAIT").waitFor();
  await click("payment");
  await page.getByText("retry scheduled", { exact: true }).first().waitFor();
  await shot("retry");
  await page.locator("h1 .SUCCEEDED").waitFor({ timeout: 20000 });
  await page.getByText("Attempt 2 · Claim 1").waitFor();
  await page.getByText("4 of 4 succeeded").waitFor();
  // A cold Kafka consumer can join after the workflow is already terminal.
  const deadline = Date.now() + 60_000;
  while (
    Date.now() < deadline &&
    (await page.locator(".timeline li").count()) < 7
  ) {
    const loaded = page.waitForResponse((r) => r.url().includes("/events?"));
    await click("Refresh from start");
    await loaded;
    await page
      .waitForFunction(
        () => document.querySelectorAll(".timeline li").length === 7,
        null,
        { timeout: 1500 },
      )
      .catch((error) => {
        if (error.name !== "TimeoutError") throw error;
      });
  }
  assert.equal(await page.locator(".timeline li").count(), 7);
  assert.equal(await page.locator(".react-flow__node .SUCCEEDED").count(), 4);
  console.log(
    id,
    page.url(),
    "4 tasks succeeded, 2 payment attempts, 7 audit events",
  );
  await shot("detail");
  await link("Executions");
  await page
    .getByRole("combobox", { name: "Workflow", exact: true })
    .selectOption(id);
  await page.getByLabel("Version", { exact: true }).fill("2");
  await click("Apply filters");
  await page.waitForURL("**/executions?workflowId=" + id + "&version=2");
  await page.getByText("Order pipeline", { exact: true }).first().waitFor();
  await link("Overview");
  await page
    .locator(".recharts-bar-rectangle path")
    .last()
    .waitFor({ state: "visible" });
  await shot("overview");
  await click("Toggle dark theme");
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "Open navigation" }).waitFor();
  await page.waitForFunction(
    () => document.querySelector(".recharts-wrapper")?.clientWidth < 390,
  );
  await shot("mobile");
  await click("Open navigation");
  await page
    .getByRole("navigation")
    .getByRole("link", { name: "Workflows" })
    .click();
  await page.getByText(id, { exact: true }).waitFor();
  await page.locator("tr").filter({ hasText: id }).getByText("Open").click();
  await page.getByText("v1 · Order pipeline").click();
  await page.waitForURL("**/" + id + "/versions/1");
  await page.getByText("Task graph · 3").waitFor();
  await shot("mobile-definition");
  assert.equal(
    await page.evaluate(() => document.documentElement.scrollWidth),
    390,
  );
  assert.deepEqual(errors, []);
  await page.setViewportSize({ width: 1366, height: 920 });
  await click("Sign out");
  await page.getByText("Sign in with your local Keycloak account.").waitFor();
  await signIn("south");
  const hidden = page.waitForResponse((r) =>
    r.url().includes("/api/v1/workflows/" + id + "/versions/2"),
  );
  await page.goto(origin + "/workflows/" + id + "/versions/2/edit");
  assert.equal((await hidden).status(), 404);
  await page.getByText("Workflow version not found.").waitFor();
  assert.equal(
    await page.getByRole("button", { name: "Create version" }).count(),
    0,
  );
  console.log(
    "Verified PKCE, sign out, south-admin isolation on known north workflow (404)",
  );
} catch (e) {
  console.error(
    "Check failed",
    e.name,
    new URL(page.url()).pathname,
    (await page.locator("h1, [role=alert], [role=status]").allTextContents())
      .join(" ")
      .slice(0, 125),
    e.stack?.split("\n").find((l) => l.includes("smoke.mjs:")),
  );
  process.exitCode = 1;
} finally {
  await browser.close();
}
