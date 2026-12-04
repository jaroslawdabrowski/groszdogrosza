import { test, expect } from '@playwright/test';
import { seedTreasurer } from './seed';
import { Api, CollectionDetailsPage, Dashboard, LoginPage, PiggyBankPage, TreasurerPanel } from './pages';

/**
 * "Anuluj zbiórkę" - a real production mistake (2026-12-04): a collection created with far too
 * large an amount immediately swept every student's whole piggy bank into itself
 * (CollectionService.addRequirementForStudent). Cancelling must give all of it back, and -
 * since the treasurer may already have created the corrected collection by then, which got
 * nothing from the (empty) piggy banks - sweep the refund into the student's other ACTIVE
 * collections, exactly like a manual cash top-up does.
 */
test.describe('cancelling a collection created by mistake', () => {
  let api: Api | undefined;
  let jasioStudentId: string | undefined;
  let studentId: string | undefined;

  test.afterEach(async () => {
    if (!api) {
      return;
    }
    if (studentId) {
      await api.deleteStudent(studentId);
    }
    if (jasioStudentId) {
      await api.deleteStudent(jasioStudentId);
    }
  });

  test('refunds every payment to the piggy banks and sweeps it into the corrected collection', async ({
    page,
    request,
    baseURL,
  }) => {
    // Two collections, a top-up and a cancel through the real UI - longer than the 30 s default.
    test.setTimeout(90_000);
    const unique = Date.now();
    const studentLastName = `Pomylkowa${unique}`;
    const studentFullName = `Zosia ${studentLastName}`;

    const login = new LoginPage(page);
    const treasurer = new TreasurerPanel(page);
    const dashboard = new Dashboard(page);
    const piggyBank = new PiggyBankPage(page);
    const collection = new CollectionDetailsPage(page);

    const seeded = seedTreasurer('skarbnik@example.com', 'Jarek', 'Skarbnik', 'Jasio', 'Skarbnik');
    jasioStudentId = seeded.studentId;

    await login.loginAs('skarbnik', 'skarbnik');
    const treasurerIdToken = await page.evaluate(() => localStorage.getItem('id_token'));
    expect(treasurerIdToken, 'expected an id_token in localStorage right after login').toBeTruthy();
    api = new Api(request, baseURL!, treasurerIdToken!);

    await treasurer.goto();
    await treasurer.addStudent('Zosia', studentLastName);
    studentId = await api.studentIdByLastName(studentLastName);
    await treasurer.goto();
    await treasurer.student(studentFullName).creditPiggyBank('50');
    await treasurer.goto();
    await treasurer.student(studentFullName).expectPiggyBankBalance('50');

    // The mistake: 500 zł instead of 50 - takes Zosia's whole 50 zł.
    const wrongTitle = `Za duża zbiórka ${unique}`;
    await treasurer.goto();
    await treasurer.createCollection(wrongTitle, 'Pomyłka', '500');
    await treasurer.goto();
    await treasurer.student(studentFullName).expectPiggyBankBalance('0');

    // The corrected collection, created before cancelling the wrong one - nothing left to sweep.
    const rightTitle = `Właściwa zbiórka ${unique}`;
    await treasurer.goto();
    await treasurer.createCollection(rightTitle, 'Poprawiona', '40');

    await dashboard.goto();
    await dashboard.openCollection(wrongTitle);
    await collection.requirements.expectPaidAmount(studentFullName, '50');
    await collection.cancel();
    await collection.expectStatus('CANCELLED');
    await expect(page.getByTestId('settle-panel')).toHaveCount(0);
    await expect(page.getByTestId('cancel-panel')).toHaveCount(0);

    // 50 zł came back; 40 zł of it went straight into the corrected collection.
    await dashboard.goto();
    await dashboard.openCollection(rightTitle);
    await collection.requirements.expectPaidAmount(studentFullName, '40');
    await collection.requirements.expectStatus(studentFullName, 'Zapłacone');

    await piggyBank.goto(studentId);
    await piggyBank.expectBalance('10');
    await piggyBank.activityLog.containsEntry(`Zbiórka "${wrongTitle}" anulowana, zwrot do skarbonki: 50 zł`);
  });
});
