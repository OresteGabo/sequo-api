'use strict';
const el = id => document.getElementById(id);
let accessToken = '';
let selected = null;
let busy = false;
let releaseOperation = null;
let riderReleaseOperation = null;
let sites = [];
let dispositionOperation = null;
let reviewOperation = null;
let customerReturnOperation = null;
let returnSiteId = "";
const relayDeviceId = sessionStorage.getItem('sequo_relay_device') || crypto.randomUUID();
sessionStorage.setItem('sequo_relay_device', relayDeviceId);
let deviceId = relayDeviceId;
let sessionKind = 'relay';
const device = { deviceId: relayDeviceId, appSource: 'SEQUO_HUB', deviceLabel: 'Relay web' };
const localAdminRequested = location.protocol === 'http:' && location.port === '5173' &&
  ['127.0.0.1', 'localhost'].includes(location.hostname) &&
  new URLSearchParams(location.search).get('session') === 'local-admin';
const requestFailed = 'L’opération n’a pas pu être confirmée. Actualisez avant de réessayer.';
const statusMessages = new Map([
  [400, 'Vérifiez les informations saisies et réessayez.'],
  [401, 'La connexion n’a pas abouti. Vérifiez le code ou reconnectez-vous.'],
  [403, 'Vous n’avez pas accès à cette opération.'],
  [404, 'Le dossier demandé est introuvable. Actualisez la liste.'],
  [409, 'Le dossier a changé. Actualisez avant de réessayer.'],
  [429, 'Trop de tentatives. Patientez avant de réessayer.'],
]);
const workflowMessages = new Map([
  ['invalid_otp', 'Le code WhatsApp est incorrect ou expiré.'],
  ['invalid_return_pin', 'Vérifiez les six chiffres du code de retour.'],
  ['invalid_pickup_code', 'Vérifiez les six chiffres du code de retrait.'],
  ['invalid_pickup_credential', 'Le code de retrait ou le QR est invalide.'],
  ['pickup_code_parcel_mismatch', 'Le code de retrait correspond à un autre colis.'],
  ['pickup_code_already_used', 'Ce code de retrait a déjà été utilisé.'],
  ['pickup_code_expired', 'Le code de retrait a expiré.'],
]);
class RelayOperatorError extends Error {
  constructor(text, response) {
    super(text);
    const id = response?.headers.get('X-Request-ID');
    this.requestId = id && /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id) ? id : '';
  }
}
function message(text) { el('message').textContent = text; }
function clearSession(clearCredentials = true) {
  accessToken = ''; selected = null; releaseOperation = null; riderReleaseOperation = null; dispositionOperation = null; reviewOperation = null; customerReturnOperation = null; returnSiteId = ''; sites = [];
  if (clearCredentials && sessionKind === 'local-admin') {
    sessionStorage.removeItem('sequo_admin_access_token'); sessionStorage.removeItem('sequo_admin_refresh_token');
  } else if (clearCredentials) sessionStorage.removeItem('sequo_relay_refresh');
  sessionKind = 'relay'; deviceId = relayDeviceId;
  el('workspace').hidden = true; el('login').hidden = false; el('detail').hidden = true;
  el('parcels').replaceChildren(); el('site').replaceChildren(); el('history').replaceChildren();
  el('parcel-title').textContent = ''; el('parcel-state').textContent = ''; el('deadlines').textContent = ''; el('return-confirmed').checked = false;
  for (const field of ['otp', 'pickup', 'qr-pickup', 'reason', 'review-note', 'return-note']) el(field).value = '';
  el('identity').checked = false;
  clearRiderHandoff();
  clearCustomerReturns(true);
}
async function request(path, options = {}, authenticated = true, retry = true) {
  const response = await fetch(path, { ...options, cache: 'no-store', headers: {
    ...(options.body ? { 'Content-Type': 'application/json' } : {}),
    ...(authenticated ? { Authorization: `Bearer ${accessToken}` } : {}),
  } });
  if (authenticated && response.status === 401 && sessionKind === 'local-admin' && retry && await refreshAdminSession()) {
    return request(path, options, authenticated, false);
  }
  if (!response.ok) {
    if (authenticated && [401, 403].includes(response.status)) {
      clearSession();
      throw new RelayOperatorError('Session expirée ou accès refusé. Reconnectez-vous.', response);
    }
    const error = response.status < 500 ? await response.json().catch(() => null) : null;
    throw new RelayOperatorError(workflowMessages.get(error?.code) || statusMessages.get(response.status) || requestFailed, response);
  }
  return response.status === 204 ? null : response.json().catch(() => { throw new RelayOperatorError(requestFailed, response); });
}
const post = (path, body, authenticated = true) => request(path, { method: 'POST', body: JSON.stringify(body) }, authenticated);
async function run(operation) {
  if (busy) return;
  busy = true; el('site').disabled = true; document.querySelectorAll('button').forEach(button => { button.disabled = true; });
  message('Chargement…');
  try { await operation(); message('À jour.'); }
  catch (error) {
    const knownError = error instanceof RelayOperatorError ? error : null;
    const reference = knownError?.requestId ? ` Référence de la demande ${knownError.requestId}.` : '';
    message(`${knownError?.message || requestFailed} Les données affichées peuvent être anciennes.${reference}`);
  }
  finally { updateDecisionDrafts(); busy = false; el('site').disabled = false; document.querySelectorAll('button').forEach(button => { button.disabled = false; }); }
}
function bind(id, operation) { el(id).addEventListener('submit', event => { event.preventDefault(); void run(async () => {
  const pending = reviewOperation || dispositionOperation || riderReleaseOperation;
  const pendingForm = reviewOperation ? 'review' : dispositionOperation ? 'seller-return' : 'rider-release';
  if (pending && ['issue', 'release', 'problem', 'review', 'seller-return', 'rider-release'].includes(id) &&
      (pending.id !== selected?.id || id !== pendingForm)) {
    throw new RelayOperatorError('Une décision reste à confirmer. Actualisez le colis concerné ou réessayez exactement la même décision.');
  }
  await operation();
}); }); }
function updateDecisionDrafts() {
  for (const [field, pending] of [['review-note', reviewOperation], ['return-note', dispositionOperation], ['rider-handoff-note', riderReleaseOperation]]) {
    el(field).readOnly = Boolean(pending);
    if (pending && pending.id === selected?.id) el(field).value = pending.note;
  }
}
function clearRiderHandoff() {
  el('rider-handoff').hidden = true; el('rider-release').hidden = true;
  el('rider-handoff-assignment').textContent = '';
  el('rider-handoff-note').value = ''; el('rider-handoff-confirmed').checked = false;
}
function matchesRiderAssignment(operation, parcel) {
  const pickup = parcel?.riderPickup;
  return Boolean(pickup) && operation.id === parcel.id && operation.siteId === parcel.relayPointId &&
    operation.body.missionId === pickup.missionId && operation.body.courierId === pickup.courierId &&
    operation.body.assignmentAttempt === pickup.assignmentAttempt;
}
function saveTokens(tokens) {
  accessToken = tokens.accessToken;
  if (sessionKind === 'local-admin') {
    sessionStorage.setItem('sequo_admin_access_token', tokens.accessToken);
    sessionStorage.setItem('sequo_admin_refresh_token', tokens.refreshToken);
  } else sessionStorage.setItem('sequo_relay_refresh', tokens.refreshToken);
}
async function refreshAdminSession() {
  const refreshToken = sessionStorage.getItem('sequo_admin_refresh_token');
  if (!refreshToken) return false;
  const response = await fetch('/api/auth/refresh', { method: 'POST', cache: 'no-store',
    headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ refreshToken, deviceId }) });
  if (!response.ok) return false;
  const tokens = await response.json();
  if (!tokens.accessToken || !tokens.refreshToken) return false;
  saveTokens(tokens); return true;
}
async function restoreLocalAdminSession() {
  // The capability-only POST carries the browser's Origin through the local proxy without sending a token.
  const capability = await fetch('/api/admin-auth/development-access', { method: 'POST', cache: 'no-store' });
  const access = capability.ok ? await capability.json() : null;
  if (access?.enabled !== true || access.mode !== 'LOCAL_DEVELOPMENT') {
    throw new RelayOperatorError('Le partage de session est disponible uniquement dans l’espace local de développement.');
  }
  const adminDevice = localStorage.getItem('sequo_admin_device_id');
  const token = sessionStorage.getItem('sequo_admin_access_token');
  const refresh = sessionStorage.getItem('sequo_admin_refresh_token');
  if (!adminDevice || (!token && !refresh)) throw new RelayOperatorError('Ouvrez SEQUO Admin dans cet onglet et connectez-vous avant les opérations relais.');
  sessionKind = 'local-admin'; deviceId = adminDevice; accessToken = token || '';
  try {
    if (!accessToken && !await refreshAdminSession()) { clearSession(); throw new RelayOperatorError('La session administrateur a expiré. Reconnectez-vous dans SEQUO Admin.'); }
    const user = await request('/api/auth/me');
    if (!user?.active || user.status !== 'ACTIVE' || !Array.isArray(user.roles) ||
        !user.roles.some(role => ['ADMIN', 'SUPER_ADMIN'].includes(role))) {
      clearSession(); throw new RelayOperatorError('Un compte administrateur SEQUO actif est requis.');
    }
    await openWorkspace();
  } catch (error) { clearSession(false); throw error; }
}
async function openWorkspace() {
  sites = await request('/api/relay/parcels/sites');
  if (!sites.length) { clearSession(sessionKind !== 'local-admin'); throw new RelayOperatorError('Aucun point relais actif attribué à ce compte. Contactez SEQUO.'); }
  el('site').replaceChildren(...sites.map(site => { const option = document.createElement('option'); option.value = site.id; option.textContent = site.name; return option; }));
  el('login').hidden = true; el('workspace').hidden = false;
  await reload();
}
async function reload() {
  selected = null; el('detail').hidden = true; el('parcels').replaceChildren();
  clearRiderHandoff();
  const siteId = el('site').value;
  clearCustomerReturns(returnSiteId !== siteId); returnSiteId = siteId;
  const parcels = await request(`/api/relay/parcels${el('overdue-only').checked ? '/overdue' : ''}?relayPointId=${encodeURIComponent(el('site').value)}`);
  el('empty').hidden = parcels.length !== 0;
  for (const parcel of parcels) {
    const item = document.createElement('li'); const button = document.createElement('button');
    button.dataset.parcelId = parcel.id; button.textContent = `${parcel.id} — ${statusLabel(parcel.status)}`;
    button.onclick = () => void run(() => showDetail(parcel.id)); item.append(button); el('parcels').append(item);
  }
  await loadCustomerReturns(siteId);
}
function clearCustomerReturns(clearIntake = false) {
  el('customer-returns').replaceChildren(); el('returns-empty').hidden = true;
  el('customer-return-detail').hidden = true; el('customer-return-title').textContent = '';
  el('customer-return-state').textContent = ''; el('customer-return-dates').textContent = '';
  el('customer-return-history').replaceChildren();
  if (clearIntake) {
    for (const field of ['customer-return-id', 'customer-return-pin', 'customer-return-note']) el(field).value = '';
    el('customer-return-received').checked = false; customerReturnOperation = null;
  }
}
function customerReturnStatus(status) {
  return ({ Requested:'Demandé', AwaitingRelayDropoff:'Dépôt attendu', DroppedAtRelay:'Reçu au relais',
    CollectedBySequo:'Collecté par SEQUO', ReceivedBySequo:'Reçu par SEQUO', UnderInspection:'En cours d’examen',
    RefundPending:'Remboursement en attente', Rejected:'Refusé' })[status] || status;
}
async function loadCustomerReturns(siteId = el('site').value) {
  el('customer-returns').replaceChildren(); el('returns-empty').hidden = true;
  const records = await request(`/api/returns/relay?relayPointId=${encodeURIComponent(siteId)}`);
  if (!Array.isArray(records) || records.some(item => item.relayPointId !== siteId)) throw new RelayOperatorError('Les retours reçus ne correspondent pas au point relais sélectionné. Actualisez.');
  el('returns-empty').hidden = records.length !== 0;
  for (const record of records) {
    const item = document.createElement('li'); const button = document.createElement('button');
    button.dataset.returnId = record.id; button.textContent = `${record.id} — ${customerReturnStatus(record.status)}`;
    button.onclick = () => void run(() => showCustomerReturn(record.id)); item.append(button); el('customer-returns').append(item);
  }
}
async function showCustomerReturn(id) {
  el('customer-return-detail').hidden = true; el('customer-return-history').replaceChildren();
  const record = await request(`/api/returns/${encodeURIComponent(id)}`);
  if (record.relayPointId !== el('site').value) throw new RelayOperatorError('Ce retour appartient à un autre point relais.');
  el('customer-return-title').textContent = record.id;
  el('customer-return-state').textContent = `${customerReturnStatus(record.status)} — ${record.relayPointId} — commande ${record.orderId}`;
  el('customer-return-dates').textContent = [['Dépôt',record.droppedAt],['Collecte SEQUO',record.collectedBySequoAt],['Réception SEQUO',record.receivedBySequoAt]]
    .filter(([,at]) => at).map(([label,at]) => `${label} : ${new Date(at).toLocaleString('fr')}`).join(' · ');
  el('customer-return-history').replaceChildren(...(record.history || []).map(event => {
    const li = document.createElement('li');
    const action = ({RELAY_DROPOFF:'Dépôt du retour',SEQUO_COLLECTION:'Collecte par SEQUO'})[event.action] || event.action;
    li.textContent = [action, event.createdAt && new Date(event.createdAt).toLocaleString('fr'), event.actorUserId, event.metadata].filter(Boolean).join(' — ');
    return li;
  }));
  el('customer-return-detail').hidden = false;
}
function statusLabel(status) {
  return ({ Deposited: 'Déposé', PickedUp: 'Retiré', Problem: 'Problème signalé', ReturnedToSeller: 'Retourné au vendeur', Delayed: 'En retard', ReturnToSellerReview: 'À examiner par SEQUO', CollectedBySequo: 'Récupéré par SEQUO', CollectedByCourier: 'Remis au coursier', Created: 'Créé' })[status] || status;
}
async function showDetail(id) {
  el('detail').hidden = true;
  const parcel = await request(`/api/relay/parcels/${encodeURIComponent(id)}`);
  if (selected?.id !== id) {
    for (const field of ['pickup', 'qr-pickup', 'reason', 'review-note', 'return-note']) el(field).value = '';
    el('identity').checked = false;
    clearRiderHandoff();
  }
  if (parcel.id !== id || parcel.relayPointId !== el('site').value) throw new RelayOperatorError('Le colis ne correspond pas au point relais sélectionné.');
  selected = parcel;
  if (riderReleaseOperation?.id === id && (parcel.status === 'CollectedByCourier' || !matchesRiderAssignment(riderReleaseOperation, parcel))) {
    riderReleaseOperation = null;
    clearRiderHandoff();
  }
  if (reviewOperation?.id === id && parcel.history.some(event => event.id === reviewOperation.event)) {
    reviewOperation = null; el('review-note').value = '';
  }
  if (dispositionOperation?.id === id && parcel.history.some(event => event.id === dispositionOperation.event)) {
    dispositionOperation = null; el('return-note').value = ''; el('return-confirmed').checked = false;
  }
  document.querySelectorAll('[data-parcel-id]').forEach(button => {
    if (button.dataset.parcelId === id) button.textContent = `${id} — ${statusLabel(selected.status)}`;
  });
  const awaitingPickup = ['Deposited', 'Delayed', 'ReturnToSellerReview'].includes(selected.status);
  const riderPickup = selected.riderPickup;
  const customerReleaseBlocked = riderPickup?.customerReleaseBlocked === true;
  if (customerReleaseBlocked) {
    releaseOperation = null;
    el('pickup').value = ''; el('qr-pickup').value = ''; el('identity').checked = false;
  }
  el('issue').hidden = !awaitingPickup || customerReleaseBlocked;
  el('release').hidden = !awaitingPickup || customerReleaseBlocked;
  el('rider-handoff').hidden = !awaitingPickup || !customerReleaseBlocked;
  el('rider-release').hidden = !awaitingPickup || riderPickup?.canReleaseToRider !== true;
  el('rider-handoff-assignment').textContent = riderPickup?.canReleaseToRider
    ? `Mission ${riderPickup.missionReference || 'référence indisponible'} · Coursier ${riderPickup.courierReference || 'à vérifier auprès de SEQUO'}`
    : 'Ce colis est réservé à une livraison par coursier. Attendez la confirmation de son affectation par SEQUO.';
  el('problem').hidden = ['PickedUp', 'CollectedBySequo', 'CollectedByCourier', 'ReturnedToSeller'].includes(selected.status);
  el('parcel-title').textContent = selected.id;
  el('parcel-state').textContent = `${statusLabel(selected.status)} — ${selected.relayPointId}`;
  el('history').replaceChildren(...selected.history.map(event => { const li = document.createElement('li'); li.textContent = `${({Deposit:'Dépôt',RelayRelease:'Retrait validé',Pickup:'Retrait',SequoCollection:'Récupération SEQUO',RiderPickupReserved:'Livraison par coursier réservée',RiderCollection:'Remise au coursier',ReturnDropoff:'Retour',Problem:'Problème',Delay:'Délai dépassé',Review:'Revue opérateur'})[event.type] || event.type} — ${new Date(event.createdAt).toLocaleString('fr')}${event.actorUserId ? ` — ${event.actorUserId}` : ''}${event.message ? ` — ${event.message}` : ''}`; return li; }));
  const deadline = selected.custody;
  el('deadlines').textContent = deadline ? `Frais éventuels strictement après : ${deadline.feeStartsAt ? new Date(deadline.feeStartsAt).toLocaleString('fr') : 'politique historique à approuver'}. Revue à 30 jours : ${new Date(deadline.reviewDueAt).toLocaleString('fr')}. Aucun tarif ajouté par cet écran.` : '';
  const overdue = deadline?.storageFeeEligible || deadline?.reviewDue;
  el('review').hidden = !overdue;
  el('seller-return').hidden = customerReleaseBlocked || !(deadline?.reviewDue && sites.find(site => site.id === selected.relayPointId)?.canReturnToSeller);
  el('detail').hidden = false;
}
bind('request-code', async () => { await post('/api/auth/whatsapp/request', { phoneNumber: el('phone').value }, false); el('verify-code').hidden = false; });
bind('verify-code', async () => { saveTokens(await post('/api/auth/whatsapp/verify', { phoneNumber: el('phone').value, code: el('otp').value, device }, false)); el('otp').value = ''; await openWorkspace(); });
bind('issue', async () => {
  if (!selected || el('issue').hidden) return;
  const id = selected.id;
  await post(`/api/relay/parcels/${encodeURIComponent(id)}/pickup-credential`, {});
  await showDetail(id);
});
bind('review', async () => {
  if (!selected) return;
  const id = selected.id;
  if (!reviewOperation) {
    const note = el('review-note').value.trim();
    if (!window.confirm(`Conserver le colis ${id} au relais ${selected.relayPointId} et consigner : ${note} ?`)) return;
    reviewOperation = {id, note, event: crypto.randomUUID(), key: crypto.randomUUID()};
  }
  const pending = reviewOperation;
  await post(`/api/relay/parcels/${encodeURIComponent(id)}/review`, {eventId: pending.event, idempotencyKey: pending.key, metadata: pending.note});
  await showDetail(id);
  if (reviewOperation && (selected.history.some(event => event.id != null) ||
      !selected.history.some(event => event.type === 'Review' && event.message === pending.note))) {
    throw new RelayOperatorError('La revue n’est pas confirmée dans l’historique serveur. Actualisez ou réessayez la même décision.');
  }
  reviewOperation = null; el('review-note').value = '';
});
bind('seller-return', async () => {
  if (!selected || !el('return-confirmed').checked) return;
  const id = selected.id; const note = el('return-note').value;
  if (!dispositionOperation) {
    if (!window.confirm(`Enregistrer le retour physique du colis ${id} au vendeur ? Référence : ${note}`)) return;
    dispositionOperation = { id, note, key: crypto.randomUUID(), event: crypto.randomUUID() };
  }
  const pending = dispositionOperation;
  await post(`/api/relay/parcels/${encodeURIComponent(id)}/return-to-seller`, {eventId: pending.event, idempotencyKey: pending.key, metadata: pending.note});
  await showDetail(id);
  if (dispositionOperation && (selected.history.some(event => event.id != null) || selected.status !== 'ReturnedToSeller')) {
    throw new RelayOperatorError('Le retour vendeur n’est pas confirmé dans l’historique serveur. Actualisez ou réessayez la même décision.');
  }
  el('return-confirmed').checked = false; el('return-note').value = ''; dispositionOperation = null;
});
bind('release', async () => {
  if (!selected || el('release').hidden) return;
  if (!el('pickup').value && !el('qr-pickup').value) throw new RelayOperatorError('Présentez un code numérique ou QR.');
  const id = selected.id;
  // Keep the same key after an uncertain network outcome; changing proof creates a new attempt.
  const proof = JSON.stringify([id, el('pickup').value, el('qr-pickup').value]);
  if (releaseOperation?.proof !== proof) releaseOperation = { proof, key: crypto.randomUUID(), event: crypto.randomUUID() };
  await post(`/api/relay/parcels/${encodeURIComponent(id)}/release`, { relayPointId: selected.relayPointId, rawNumericCode: el('pickup').value || null, rawQrNonce: el('qr-pickup').value || null, identityDocumentMatched: el('identity').checked, eventId: releaseOperation.event, idempotencyKey: releaseOperation.key });
  el('pickup').value = ''; el('qr-pickup').value = ''; el('identity').checked = false; releaseOperation = null;
  await showDetail(id);
});
bind('rider-release', async () => {
  const pickup = selected?.riderPickup;
  if (!selected || el('rider-release').hidden || pickup?.canReleaseToRider !== true ||
      !pickup.courierId || pickup.assignmentAttempt == null || !el('rider-handoff-confirmed').checked) return;
  const id = selected.id;
  if (!riderReleaseOperation) {
    const note = el('rider-handoff-note').value.trim();
    if (!note || note.length > 1000) throw new RelayOperatorError('Saisissez une note de remise physique de 1 à 1 000 caractères.');
    const reference = selected.parcelReference || selected.publicReference || id;
    const courier = pickup.courierReference || 'affecté à cette mission';
    if (!window.confirm(`Confirmer la remise physique du colis ${reference} au coursier ${courier} ?`)) return;
    riderReleaseOperation = {
      id, siteId: selected.relayPointId, note,
      body: { missionId: pickup.missionId, courierId: pickup.courierId, assignmentAttempt: pickup.assignmentAttempt, proofMetadata: note, idempotencyKey: crypto.randomUUID() },
    };
  }
  if (!matchesRiderAssignment(riderReleaseOperation, selected)) throw new RelayOperatorError('L’affectation du coursier a changé. Actualisez le colis.');
  await post(`/api/relay/parcels/${encodeURIComponent(id)}/release-to-rider`, riderReleaseOperation.body);
  await showDetail(id);
  if (selected?.status !== 'CollectedByCourier') throw new RelayOperatorError('La remise au coursier n’est pas confirmée. Actualisez le colis.');
});
bind('return-intake', async () => {
  const id = el('customer-return-id').value.trim(); const pin = el('customer-return-pin').value;
  const siteId = el('site').value; const note = el('customer-return-note').value.trim();
  if (!id || !/^[0-9]{6}$/.test(pin) || !el('customer-return-received').checked) throw new RelayOperatorError('Saisissez la référence, le code PIN et confirmez la réception physique du colis.');
  const proof = JSON.stringify([id, siteId, pin, note]);
  if (customerReturnOperation?.proof !== proof) customerReturnOperation = { proof, key: crypto.randomUUID() };
  const saved = await post(`/api/returns/${encodeURIComponent(id)}/relay-dropoff`, {
    relayPointId: siteId, rawReturnPin: pin, idempotencyKey: customerReturnOperation.key, metadata: note || null,
  });
  if (!saved?.id || saved.relayPointId !== siteId) throw new RelayOperatorError('La réception du retour n’a pas pu être confirmée pour ce point relais. Actualisez.');
  await loadCustomerReturns(siteId); await showCustomerReturn(saved.id);
  for (const field of ['customer-return-id', 'customer-return-pin', 'customer-return-note']) el(field).value = '';
  el('customer-return-received').checked = false; customerReturnOperation = null;
});
bind('problem', async () => { if (!selected) return; const id = selected.id; await post(`/api/relay/parcels/${encodeURIComponent(id)}/problem`, { eventId: crypto.randomUUID(), idempotencyKey: crypto.randomUUID(), metadata: el('reason').value }); el('reason').value = ''; await showDetail(id); });
el('reload').onclick = () => void run(reload);
el('evaluate').onclick = () => void run(async () => { await post('/api/relay/parcels/deadlines/evaluate', {relayPointId: el('site').value}); await reload(); });
el('overdue-only').onchange = () => void run(reload);
el('site').onchange = () => void run(reload);
el('logout').onclick = () => void run(async () => {
  const admin = sessionKind === 'local-admin';
  try { await post('/api/auth/logout', { refreshToken: sessionStorage.getItem(admin ? 'sequo_admin_refresh_token' : 'sequo_relay_refresh'), deviceId }, !admin); }
  finally { clearSession(); }
});
const refreshToken = sessionStorage.getItem('sequo_relay_refresh');
if (localAdminRequested) void run(restoreLocalAdminSession);
else if (refreshToken) void run(async () => { try { saveTokens(await post('/api/auth/refresh', { refreshToken, deviceId }, false)); await openWorkspace(); } catch (error) { clearSession(); throw error; } });
