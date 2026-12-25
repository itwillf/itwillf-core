import { defineConfig, devices } from '@playwright/test'

// The tests drive the dev app (web/src/test, com.itwillf.devweb): the live page on a
// throwaway database, with endpoints for test events. Needs Docker.
export default defineConfig({
  testDir: 'e2e',
  // The scanner status is shared, so one test at a time.
  workers: 1,
  forbidOnly: !!process.env.CI,
  use: { baseURL: 'http://localhost:8080' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: {
    // The page is built here, and Gradle told to leave the UI alone: its `npm ci` would
    // replace node_modules while Playwright is running from it.
    command: 'npm run build && ../gradlew -p .. :web:bootTestRun -PskipUi',
    // Answers 503 until the app has read the database.
    url: 'http://localhost:8080/api/status',
    timeout: 180_000,
    // Playwright drops it by default, and the app's log is what explains a failed run on CI.
    stdout: 'pipe',
  },
})
