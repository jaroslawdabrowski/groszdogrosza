import { Component, computed, inject, signal } from '@angular/core';
import { Observable } from 'rxjs';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { FormsModule } from '@angular/forms';
import { MatIconModule } from '@angular/material/icon';
import { TranslatePipe, TranslateService } from '@ngx-translate/core';
import { ParentApiService } from '../core/parent-api.service';
import { ClassApiService } from '../core/class-api.service';
import { CurrentUserService } from '../core/current-user.service';
import { StudentApiService } from '../core/student-api.service';
import { CollectionApiService } from '../core/collection-api.service';
import { Parent, Student } from '../core/models';
import { LoadingSpinner } from '../shared/loading-spinner/loading-spinner';
import { MoneyPipe } from '../shared/money.pipe';

/** The panel's three tabs, mirrored in the URL (`?tab=`) so "Nowa zbiórka" can be linked to. */
type PanelTab = 'students' | 'new' | 'payment';
const PANEL_TABS: PanelTab[] = ['students', 'new', 'payment'];

@Component({
  selector: 'app-treasurer-panel',
  imports: [RouterLink, FormsModule, MatIconModule, TranslatePipe, LoadingSpinner, MoneyPipe],
  templateUrl: './treasurer-panel.html',
  styleUrl: './treasurer-panel.scss',
})
export class TreasurerPanel {
  private readonly parentApi = inject(ParentApiService);
  private readonly studentApi = inject(StudentApiService);
  private readonly collectionApi = inject(CollectionApiService);
  private readonly translate = inject(TranslateService);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);

  readonly tabs = PANEL_TABS;
  readonly tab = signal<PanelTab>(this.tabFromUrl());

  /** Which student's/parent's row has its actions unfolded - at most one at a time. */
  readonly openActionsId = signal<string | null>(null);

  readonly students = signal<Student[]>([]);
  /** Only guards the FIRST load (a Lambda cold start can take real seconds - see
   *  LoadingSpinner's javadoc) - reloadStudents() is called again after every add/edit/
   *  delete action, but this only ever goes false→false after the first time, so those
   *  refreshes never flash the whole panel back to a spinner. */
  readonly loadingStudents = signal(true);
  /** Sum of every student's own piggy bank balance - "how much of parents' money am I
   *  currently holding", shown as a widget at the top of the panel. Purely derived from
   *  `students()`, which the backend already only ever returns to a treasurer
   *  (`StudentResource.list` - see `AuthorizationSupport.requireTreasurer`) - this page
   *  itself is also behind `treasurerGuard`, so there's no separate access check needed
   *  here, the widget just inherits both. */
  readonly totalPiggyBankBalance = computed(() => this.students().reduce((sum, s) => sum + s.piggyBankBalance, 0));
  private readonly currentUser = inject(CurrentUserService);
  private readonly classApi = inject(ClassApiService);
  readonly bankAccountNumber = signal('');
  readonly blikPhoneNumber = signal('');
  readonly paymentInfoSaved = signal(false);

  /** Per-parent feedback for the account-creation/resend/edit/delete actions, keyed by
   *  parent id - a translation key plus whether it's a success or error, rendered next to
   *  that row only. */
  readonly accountStatus = signal<Record<string, { kind: 'success' | 'error'; key: string } | undefined>>({});
  readonly accountActionInFlight = signal<Record<string, boolean>>({});

  /** Which parent's row is currently showing the inline edit form, if any - only one at a time. */
  readonly editingParentId = signal<string | null>(null);
  readonly editFirstName = signal('');
  readonly editLastName = signal('');
  readonly editEmail = signal('');
  readonly editExpectedSenderName = signal('');

  /** Which student's card is showing the inline "edit name" form. */
  readonly editingStudentId = signal<string | null>(null);
  readonly editStudentFirstName = signal('');
  readonly editStudentLastName = signal('');

  /** Which student's card is showing the inline "credit piggy bank" form - e.g. the
   *  treasurer received cash by hand and wants to add it without waiting for a bank
   *  transfer. Deliberately credit-only (adds to the existing balance, backend rejects a
   *  negative amount) - never a "set the balance to X" control, so this can't be used to
   *  silently erase money that's actually there. */
  readonly creditingStudentId = signal<string | null>(null);
  readonly creditAmount = signal<number>(0);

  /** Which student's card currently has its "add parent" mini-form open (a student has at
   *  most 2 parent slots - see the backend Parent.studentId javadoc). */
  readonly addingParentToStudentId = signal<string | null>(null);
  readonly newParentFirstName = signal('');
  readonly newParentLastName = signal('');
  readonly newParentEmail = signal('');
  readonly newParentExpectedSenderName = signal('');

  readonly newStudentFirstName = signal('');
  readonly newStudentLastName = signal('');
  readonly studentCreated = signal(false);

  readonly newCollectionTitle = signal('');
  readonly newCollectionDescription = signal('');
  /** null = the field is empty (rather than a misleading pre-filled 0). */
  readonly newCollectionBaseAmount = signal<number | null>(null);
  readonly collectionCreated = signal(false);
  /** Field errors of the "Nowa zbiórka" form, shown once the treasurer tries to submit -
   *  see NewCollectionPolicy on the backend, which enforces the same rules. */
  readonly collectionErrors = signal<{ title?: string; amount?: string; students?: string; server?: string }>({});
  /** Guards against a double click creating the collection twice. */
  readonly creatingCollection = signal(false);
  /** Students unchecked on the "who's in this collection" checklist - not every collection
   *  includes every student (e.g. a trip a student already can't attend). Tracking the
   *  excluded set rather than the included one means a newly-added student defaults to
   *  included without any extra bookkeeping. */
  readonly excludedStudentIdsForNewCollection = signal<ReadonlySet<string>>(new Set());

  constructor() {
    this.reloadStudents();
    this.currentUser.load().subscribe();
    this.classApi.get().subscribe((schoolClass) => {
      this.bankAccountNumber.set(schoolClass.bankAccountNumber ?? '');
      this.blikPhoneNumber.set(schoolClass.blikPhoneNumber ?? '');
    });
  }

  selectTab(tab: PanelTab): void {
    this.tab.set(tab);
    this.router.navigate([], { queryParams: { tab: tab === 'students' ? null : tab }, replaceUrl: true });
  }

  private tabFromUrl(): PanelTab {
    const requested = this.route.snapshot.queryParamMap.get('tab') as PanelTab | null;
    return requested && PANEL_TABS.includes(requested) ? requested : 'students';
  }

  toggleActions(id: string): void {
    this.openActionsId.update((current) => (current === id ? null : id));
  }

  isActionsOpen(id: string): boolean {
    return this.openActionsId() === id;
  }

  includedInNewCollectionCount(): number {
    return this.students().filter((s) => this.isStudentIncludedInNewCollection(s.id)).length;
  }

  reloadStudents(): void {
    this.studentApi.list().subscribe({
      next: (students) => {
        this.students.set(students);
        this.loadingStudents.set(false);
      },
      error: () => this.loadingStudents.set(false),
    });
  }

  savePaymentInfo(): void {
    this.classApi.updatePaymentInfo(this.bankAccountNumber(), this.blikPhoneNumber()).subscribe(() => {
      this.paymentInfoSaved.set(true);
    });
  }

  createStudent(): void {
    this.studentApi.create(this.newStudentFirstName(), this.newStudentLastName()).subscribe(() => {
      this.newStudentFirstName.set('');
      this.newStudentLastName.set('');
      this.studentCreated.set(true);
      this.reloadStudents();
    });
  }

  createCollection(): void {
    if (this.creatingCollection()) {
      return;
    }
    const includedStudentIds = this.students()
      .map((s) => s.id)
      .filter((id) => this.isStudentIncludedInNewCollection(id));
    const title = (this.newCollectionTitle() ?? '').trim();
    const amount = Number(this.newCollectionBaseAmount());

    const errors: { title?: string; amount?: string; students?: string } = {};
    if (!title) {
      errors.title = 'treasurer.errors.title';
    }
    if (!(amount > 0)) {
      errors.amount = 'treasurer.errors.amount';
    }
    if (includedStudentIds.length === 0) {
      errors.students = 'treasurer.errors.students';
    }
    this.collectionErrors.set(errors);
    this.collectionCreated.set(false);
    if (Object.keys(errors).length > 0) {
      return;
    }

    // Creating a collection immediately takes money out of piggy banks (backend
    // CollectionService.addRequirementForStudent) - a wrong amount once emptied every piggy
    // bank in the class, so say how much before committing.
    const included = this.students().filter((s) => includedStudentIds.includes(s.id));
    const fromPiggyBanks = included.reduce((sum, s) => sum + Math.min(Math.max(s.piggyBankBalance, 0), amount), 0);
    const money = new MoneyPipe();
    const confirmed = window.confirm(this.translate.instant('treasurer.createConfirm', {
      title,
      amount: money.transform(amount),
      count: included.length,
      total: money.transform(amount * included.length),
      fromPiggyBanks: money.transform(Math.round(fromPiggyBanks * 100) / 100),
    }));
    if (!confirmed) {
      return;
    }

    this.creatingCollection.set(true);
    this.collectionApi.create(title, this.newCollectionDescription(), amount, includedStudentIds).subscribe({
      next: () => {
        this.creatingCollection.set(false);
        this.newCollectionTitle.set('');
        this.newCollectionDescription.set('');
        this.newCollectionBaseAmount.set(null);
        this.excludedStudentIdsForNewCollection.set(new Set());
        this.collectionCreated.set(true);
      },
      error: () => {
        this.creatingCollection.set(false);
        this.collectionErrors.set({ server: 'treasurer.errors.createFailed' });
      },
    });
  }

  isStudentIncludedInNewCollection(studentId: string): boolean {
    return !this.excludedStudentIdsForNewCollection().has(studentId);
  }

  setStudentIncludedInNewCollection(studentId: string, included: boolean): void {
    this.excludedStudentIdsForNewCollection.update((excluded) => {
      const next = new Set(excluded);
      if (included) {
        next.delete(studentId);
      } else {
        next.add(studentId);
      }
      return next;
    });
  }

  // --- student name edit ---

  startEditStudent(student: Student): void {
    this.openActionsId.set(null);
    this.editingStudentId.set(student.id);
    this.editStudentFirstName.set(student.firstName);
    this.editStudentLastName.set(student.lastName);
  }

  cancelEditStudent(): void {
    this.editingStudentId.set(null);
  }

  isEditingStudent(studentId: string): boolean {
    return this.editingStudentId() === studentId;
  }

  saveEditStudent(studentId: string): void {
    this.studentApi.update(studentId, this.editStudentFirstName(), this.editStudentLastName()).subscribe({
      next: () => {
        this.editingStudentId.set(null);
        this.reloadStudents();
      },
      error: () => this.setAccountStatus(studentId, 'error', 'treasurer.editFailed'),
    });
  }

  /** A student whose parent list includes the currently logged-in treasurer - deleting it
   *  would delete the treasurer's own account, so the delete button is disabled for it. */
  isOwnStudent(student: Student): boolean {
    return student.parents.some((p) => this.isOwnParentRecord(p));
  }

  /** The logged-in treasurer's own parent record - they can't delete themselves. */
  isOwnParentRecord(parent: Parent): boolean {
    return this.currentUser.ownParentIds().includes(parent.id);
  }

  deleteStudent(student: Student): void {
    const confirmed = window.confirm(
      this.translate.instant('treasurer.deleteStudentConfirm', { name: `${student.firstName} ${student.lastName}` }),
    );
    if (!confirmed) {
      return;
    }
    this.studentApi.delete(student.id).subscribe({
      next: () => this.reloadStudents(),
      error: () => this.setAccountStatus(student.id, 'error', 'treasurer.deleteFailed'),
    });
  }

  // --- manual piggy bank top-up (cash received by hand, not a bank transfer) ---

  startCreditPiggyBank(studentId: string): void {
    this.openActionsId.set(null);
    this.creditingStudentId.set(studentId);
    this.creditAmount.set(0);
    this.accountStatus.update((s) => ({ ...s, [studentId]: undefined }));
  }

  cancelCreditPiggyBank(): void {
    this.creditingStudentId.set(null);
  }

  isCreditingPiggyBank(studentId: string): boolean {
    return this.creditingStudentId() === studentId;
  }

  creditPiggyBank(studentId: string): void {
    const amount = this.creditAmount();
    if (!(amount > 0)) {
      this.setAccountStatus(studentId, 'error', 'treasurer.creditAmountInvalid');
      return;
    }
    this.studentApi.creditPiggyBank(studentId, amount).subscribe({
      next: () => {
        this.creditingStudentId.set(null);
        this.setAccountStatus(studentId, 'success', 'treasurer.creditSuccess');
        this.reloadStudents();
      },
      error: () => this.setAccountStatus(studentId, 'error', 'treasurer.creditFailed'),
    });
  }

  // --- add parent to a student ---

  startAddParent(studentId: string): void {
    this.openActionsId.set(null);
    this.addingParentToStudentId.set(studentId);
    this.newParentFirstName.set('');
    this.newParentLastName.set('');
    this.newParentEmail.set('');
    this.newParentExpectedSenderName.set('');
  }

  cancelAddParent(): void {
    this.addingParentToStudentId.set(null);
  }

  isAddingParentTo(studentId: string): boolean {
    return this.addingParentToStudentId() === studentId;
  }

  addParent(studentId: string): void {
    this.studentApi
      .addParent(studentId, this.newParentFirstName(), this.newParentLastName(), this.newParentEmail(), this.newParentExpectedSenderName())
      .subscribe({
        next: () => {
          this.addingParentToStudentId.set(null);
          this.reloadStudents();
        },
        error: (err) =>
          this.setAccountStatus(studentId, 'error', err.status === 409 ? 'treasurer.tooManyParents' : 'treasurer.editFailed'),
      });
  }

  // --- parent edit/delete ---

  startEdit(parent: Parent): void {
    this.openActionsId.set(null);
    this.editingParentId.set(parent.id);
    this.editFirstName.set(parent.firstName);
    this.editLastName.set(parent.lastName);
    this.editEmail.set(parent.email);
    this.editExpectedSenderName.set(parent.expectedSenderName);
    this.accountStatus.update((s) => ({ ...s, [parent.id]: undefined }));
  }

  cancelEdit(): void {
    this.editingParentId.set(null);
  }

  isEditing(parentId: string): boolean {
    return this.editingParentId() === parentId;
  }

  saveEdit(parentId: string): void {
    this.parentApi.update(parentId, this.editFirstName(), this.editLastName(), this.editEmail(), this.editExpectedSenderName()).subscribe({
      next: () => {
        this.editingParentId.set(null);
        this.reloadStudents();
      },
      error: () => this.setAccountStatus(parentId, 'error', 'treasurer.editFailed'),
    });
  }

  deleteParent(parent: Parent): void {
    const confirmed = window.confirm(
      this.translate.instant('treasurer.deleteConfirm', { name: `${parent.firstName} ${parent.lastName}` }),
    );
    if (!confirmed) {
      return;
    }
    this.parentApi.delete(parent.id).subscribe({
      next: () => this.reloadStudents(),
      error: () => this.setAccountStatus(parent.id, 'error', 'treasurer.deleteFailed'),
    });
  }

  initialsFor(person: { firstName: string; lastName: string }): string {
    return `${person.firstName.charAt(0)}${person.lastName.charAt(0)}`.toUpperCase();
  }

  isAccountActionInFlight(parentId: string): boolean {
    return this.accountActionInFlight()[parentId] === true;
  }

  accountStatusFor(id: string): { kind: 'success' | 'error'; key: string } | undefined {
    return this.accountStatus()[id];
  }

  createAccount(parent: Parent): void {
    this.runAccountAction(parent.id, this.parentApi.createCognitoAccount(parent.id), 'treasurer.accountCreated', (err) =>
      err.status === 409 ? 'treasurer.accountAlreadyExists' : 'treasurer.accountActionFailed',
    );
  }

  resendInvitation(parent: Parent): void {
    this.runAccountAction(parent.id, this.parentApi.resendCognitoInvitation(parent.id), 'treasurer.invitationResent', () =>
      'treasurer.accountActionFailed',
    );
  }

  private runAccountAction(
    parentId: string,
    request: Observable<void>,
    successKey: string,
    errorKeyFor: (err: { status: number }) => string,
  ): void {
    this.accountActionInFlight.update((s) => ({ ...s, [parentId]: true }));
    this.accountStatus.update((s) => ({ ...s, [parentId]: undefined }));
    request.subscribe({
      next: () => {
        this.accountActionInFlight.update((s) => ({ ...s, [parentId]: false }));
        this.accountStatus.update((s) => ({ ...s, [parentId]: { kind: 'success', key: successKey } }));
      },
      error: (err) => {
        this.accountActionInFlight.update((s) => ({ ...s, [parentId]: false }));
        this.accountStatus.update((s) => ({ ...s, [parentId]: { kind: 'error', key: errorKeyFor(err) } }));
      },
    });
  }

  private setAccountStatus(id: string, kind: 'success' | 'error', key: string): void {
    this.accountStatus.update((s) => ({ ...s, [id]: { kind, key } }));
  }
}
