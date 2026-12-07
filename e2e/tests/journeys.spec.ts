import { expect, test, type Locator, type Page } from '@playwright/test'

// End-to-end user journeys against the real stack (React -> nginx -> Spring Boot -> PostgreSQL).
// Screenshots land in e2e/screenshots and are what the README shows.

const PASSWORD = process.env.LEDGERGUARD_DEMO_PASSWORD ?? ''
const SHOTS = 'screenshots'
const run = Date.now().toString().slice(-6)

async function login(page: Page, user: string) {
  expect(PASSWORD, 'LEDGERGUARD_DEMO_PASSWORD must be set').not.toBe('')
  await page.goto('/')
  await page.getByLabel('Demo user').selectOption(user)
  await page.getByLabel('Password').fill(PASSWORD)
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('heading', { name: 'Operations overview' })).toBeVisible()
}

async function nav(page: Page, label: string, heading: string) {
  await page.getByRole('navigation', { name: 'Primary' }).getByRole('link', { name: label }).click()
  await expect(page.getByRole('heading', { name: heading, level: 1 })).toBeVisible()
}

async function selectByText(select: Locator, text: string) {
  const value = await select.locator('option', { hasText: text }).first().getAttribute('value')
  expect(value, `option containing "${text}"`).toBeTruthy()
  await select.selectOption(value!)
}

function card(page: Page, title: RegExp): Locator {
  return page.locator('section').filter({ has: page.getByRole('heading', { name: title }) })
}

test('rejects a wrong password', async ({ page }) => {
  await page.goto('/')
  await page.getByLabel('Password').fill('definitely-wrong-password')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('alert')).toContainText('credentials')
  await page.screenshot({ path: `${SHOTS}/00-login.png` })
})

test('operator: create accounts, move money, inspect the journal', async ({ page }) => {
  const alice = `E2E Alice ${run}`
  const bob = `E2E Bob ${run}`
  await login(page, 'operator')

  await nav(page, 'Accounts', 'Accounts')
  for (const name of [alice, bob]) {
    await page.getByLabel('Account name').fill(name)
    await page.getByRole('button', { name: 'Create account' }).click()
    await expect(page.getByRole('link', { name: /LG-/ }).first()).toBeVisible()
    await expect(page.getByText(name)).toBeVisible()
  }

  await nav(page, 'Transactions', 'Transactions')
  const form = card(page, /Submit a simulated transaction/)

  await form.getByLabel('Type').selectOption('deposit')
  await selectByText(form.getByLabel('To account'), alice)
  await form.getByLabel('Amount (USD)').fill('1000.00')
  await form.getByRole('button', { name: 'Submit' }).click()
  await expect(form.getByText('POSTED')).toBeVisible()

  await form.getByLabel('Type').selectOption('transfer')
  await selectByText(form.getByLabel('From account'), alice)
  await selectByText(form.getByLabel('To account'), bob)
  await form.getByLabel('Amount (USD)').fill('250.00')
  await form.getByRole('button', { name: 'Submit' }).click()
  await expect(form.getByText('$250.00')).toBeVisible()
  await expect(form.getByText('POSTED')).toBeVisible()

  await form.getByLabel('Type').selectOption('withdrawal')
  await selectByText(form.getByLabel('From account'), bob)
  await form.getByLabel('Amount (USD)').fill('900.00')
  await form.getByRole('button', { name: 'Submit' }).click()
  await expect(form.getByText('REJECTED')).toBeVisible()
  await expect(form.getByText(/Available balance 250.00 is less than the requested 900.00/)).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/03-transactions.png`, fullPage: true })

  // Open the transfer and check its journal balances.
  await page.locator('tbody tr').filter({ hasText: 'TRANSFER' }).filter({ hasText: '$250.00' }).first()
    .getByRole('link').click()
  await expect(page.getByText('Balanced')).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/04-transaction-detail.png`, fullPage: true })

  await nav(page, 'Ledger & integrity', 'Ledger & integrity')
  await expect(page.getByLabel('fail')).toHaveCount(0)
  await expect(page.getByLabel('pass')).toHaveCount(5)
  await page.screenshot({ path: `${SHOTS}/05-ledger-integrity.png`, fullPage: true })

  await nav(page, 'Accounts', 'Accounts')
  await page.screenshot({ path: `${SHOTS}/02-accounts.png`, fullPage: true })
})

test('operator: every Simulation Lab scenario passes against the real database', async ({ page }) => {
  await login(page, 'operator')
  await nav(page, 'Simulation Lab', 'Simulation Lab')

  const scenarios: [RegExp, RegExp][] = [
    [/Concurrent withdrawals/, /1 posted, 1 rejected, 0 technical errors/],
    [/Duplicate submissions/, /executed 1, replayed 49, errors 0/],
    [/Failure mid-posting/, /follow-up transfer POSTED/],
    [/Broker outage/, /Event eventually published after recovery/],
  ]
  for (const [title, outcome] of scenarios) {
    const c = card(page, title)
    await c.getByRole('button', { name: 'Run' }).click()
    await expect(c.getByText(outcome)).toBeVisible({ timeout: 60_000 })
    await expect(c.getByLabel('fail')).toHaveCount(0)
  }
  await page.screenshot({ path: `${SHOTS}/06-simulation-lab.png`, fullPage: true })

  await page.getByRole('navigation', { name: 'Primary' }).getByRole('link', { name: 'Overview' }).click()
  await expect(page.getByText('Healthy')).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/01-overview.png`, fullPage: true })
})

test('operator: reconciliation finds planted discrepancies and an exception is resolved', async ({ page }) => {
  await login(page, 'operator')
  await nav(page, 'Simulation Lab', 'Simulation Lab')
  const c = card(page, /Reconciliation with planted discrepancies/)
  await c.getByRole('button', { name: 'Run' }).click()
  await expect(c.getByText(/7 statement lines, 6 ledger records, 3 matched, 5 exceptions/)).toBeVisible({ timeout: 60_000 })
  await expect(c.getByLabel('fail')).toHaveCount(0)
  await expect(c.getByLabel('pass')).toHaveCount(7)

  await c.getByRole('link', { name: /Open this run in Reconciliation/ }).click()
  await expect(page.getByRole('heading', { name: 'Reconciliation', level: 1 })).toBeVisible()
  await expect(page.getByText('MATCHED BY ATTRIBUTES')).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/09-reconciliation.png`, fullPage: true })

  const amountRow = page.locator('tbody tr').filter({ hasText: 'AMOUNT_MISMATCH' })
  await amountRow.getByRole('button', { name: 'Resolve' }).click()
  await expect(amountRow.getByRole('alert')).toContainText('requires a note')
  await amountRow.getByLabel('Note for AMOUNT_MISMATCH').fill('Bank deducted a 0.50 fee; fee booked separately')
  await amountRow.getByRole('button', { name: 'Resolve' }).click()
  await expect(amountRow.getByText('RESOLVED')).toBeVisible()
  await expect(amountRow.getByText('Bank deducted a 0.50 fee')).toBeVisible()
})

test('approver: reverses a transfer it did not initiate', async ({ page }) => {
  await login(page, 'approver')
  await nav(page, 'Transactions', 'Transactions')
  await page.getByLabel('Type').selectOption('TRANSFER')
  await page.getByLabel('Status').selectOption('POSTED')
  await page.getByRole('link', { name: /^TX-/ }).first().click()
  await page.getByLabel('Reversal reason').fill('E2E: customer dispute')
  await page.getByRole('button', { name: 'Post reversal' }).click()
  await expect(page.getByText('REVERSED', { exact: true })).toBeVisible()
  await expect(page.getByText('Reversed by')).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/07-reversal.png`, fullPage: true })
})

test('manual approval: a large withdrawal waits, then a different user approves and posts it', async ({ page }) => {
  const carol = `E2E Carol ${run}`
  await login(page, 'operator')
  await nav(page, 'Accounts', 'Accounts')
  await page.getByLabel('Account name').fill(carol)
  await page.getByRole('button', { name: 'Create account' }).click()
  await expect(page.getByText(carol)).toBeVisible()

  await nav(page, 'Transactions', 'Transactions')
  const form = card(page, /Submit a simulated transaction/)
  await form.getByLabel('Type').selectOption('deposit')
  await selectByText(form.getByLabel('To account'), carol)
  await form.getByLabel('Amount (USD)').fill('20000.00')
  await form.getByRole('button', { name: 'Submit' }).click()
  await expect(form.getByText('POSTED')).toBeVisible()

  await form.getByLabel('Type').selectOption('withdrawal')
  await selectByText(form.getByLabel('From account'), carol)
  await form.getByLabel('Amount (USD)').fill('15000.00')
  await form.getByRole('button', { name: 'Submit' }).click()
  await expect(form.getByText('PENDING_APPROVAL')).toBeVisible()
  const reference = (await form.getByRole('link', { name: /^TX-/ }).textContent())!.trim()

  await page.getByRole('button', { name: 'Sign out' }).click()
  await login(page, 'approver')
  await page.getByRole('link', { name: /Awaiting approval/ }).click()
  await expect(page.getByLabel('Status')).toHaveValue('PENDING_APPROVAL')
  await page.getByRole('link', { name: reference, exact: true }).click()
  await expect(page.getByText('Awaiting approval: nothing is posted')).toBeVisible()
  await page.getByLabel('Decision note').fill('E2E: confirmed with the customer')
  await page.screenshot({ path: `${SHOTS}/11-approval.png`, fullPage: true })
  await page.getByRole('button', { name: 'Approve and post' }).click()
  await expect(page.getByText('POSTED', { exact: true })).toBeVisible()
  await expect(page.getByText('Balanced')).toBeVisible()
  await expect(page.getByText('E2E: confirmed with the customer')).toBeVisible()
})

test('auditor: reads the audit trail; viewer cannot see the Simulation Lab', async ({ page }) => {
  await login(page, 'auditor')
  await nav(page, 'Audit trail', 'Audit trail')
  await expect(page.getByText('TRANSACTION_REVERSED').first()).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/08-audit-trail.png`, fullPage: true })

  await page.getByRole('button', { name: 'Sign out' }).click()
  await login(page, 'viewer')
  await expect(page.getByRole('link', { name: 'Simulation Lab' })).toHaveCount(0)
  await expect(page.getByRole('link', { name: 'Audit trail' })).toHaveCount(0)
})

test('grafana: operations dashboard renders with live metrics', async ({ browser }) => {
  const grafana = process.env.GRAFANA_URL
  test.skip(!grafana, 'GRAFANA_URL not set (observability profile not running)')
  const context = await browser.newContext({ viewport: { width: 1440, height: 1100 } })
  const page = await context.newPage()
  // Grafana's UI uses its own login form (Basic auth only applies to its HTTP API).
  await page.goto(`${grafana}/login`)
  await page.locator('input[name="user"]').fill('admin')
  await page.locator('input[name="password"]').fill(process.env.GRAFANA_ADMIN_PASSWORD ?? PASSWORD)
  await page.getByRole('button', { name: /log in/i }).click()
  await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 30_000 })
  await page.goto(`${grafana}/d/ledgerguard-ops/ledgerguard-operations?orgId=1&from=now-15m&to=now&kiosk`)
  await expect(page.getByText('Transactions by outcome')).toBeVisible({ timeout: 30_000 })
  await expect(page.getByText('Transaction latency (p50 / p95 / p99)')).toBeVisible()
  await page.waitForTimeout(4000) // let panels finish querying Prometheus
  // Viewport capture: Grafana virtualizes its panel grid, and a fullPage capture rendered blank.
  await page.screenshot({ path: `${SHOTS}/10-grafana.png` })
  await context.close()
})
