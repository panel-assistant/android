// Local profile status and recovery, mirroring profilesBody(strings) inside the production page shell.
import { tabbedPage } from '../harness.mjs';

export function profilesBody(s) {
  const t = key => s.t(key);
  return `<main class="profile-page">
  <section class="card">
    <h2>${t('shell.nav.profile')}</h2>
    <p id="profile-management">${t('profiles.management.central')}</p>
    <p>${t('profiles.management.offline')}</p>
    <div id="profile-status" role="status" aria-live="polite">${t('profiles.status.loading_catalog')}</div>
    <dl id="profile-runtime"></dl>
    <div id="profile-catalog-issues"></div>
    <p>
      <button class="pbtn" id="profile-auto" type="button" data-hardened-approval aria-describedby="hardened-approval-description" disabled>${t('profiles.action.use_automatic')}</button>
      <button class="pbtn" id="profile-rollback" type="button" data-hardened-approval aria-describedby="hardened-approval-description" disabled>${t('profiles.action.rollback')}</button>
      <button class="pbtn" id="profile-export" type="button" disabled>${t('profiles.action.export')}</button>
    </p>
  </section>
</main>
<dialog id="profile-modal" aria-labelledby="profile-modal-title">
  <h2 id="profile-modal-title"></h2><p id="profile-modal-detail" style="white-space:pre-wrap;overflow-wrap:anywhere"></p>
  <p><button class="pbtn" id="profile-modal-cancel" type="button">${t('profiles.action.cancel')}</button>
  <button class="pbtn primary" id="profile-modal-confirm" type="button" data-hardened-approval aria-describedby="hardened-approval-description">${t('profiles.action.confirm')}</button></p>
</dialog>
<script src="assets/profiles.js"></script>`;
}

export default {
  name: 'profiles', path: '/profiles',
  views: [519, 520, 856, 857, 1049, 1050].map(width => ({name:`profiles-${width}`,tier:'supported',width,height:width > 1000 ? 900 : 800})),
  html(context) {
    return tabbedPage({...context, active:'profiles', sectionTitle:context.s.text('shell.nav.profile'),body:profilesBody(context.s),prefixes:['shell.','profiles.','runtime.']});
  },
  api(url) {
    if (url.pathname !== '/api/v1/profiles') return {};
    return {
      catalog_revision:19,
      active:{display_name:'Generic panel profile with a deliberately long visible name',ref:{id:'generic',revision:'a'.repeat(64)}},
      selection:{mode:'auto'},rollback_auto:true,
      activation:{state:'pending',message:'Profile activation awaits the panel service restart.'},
      issues:[{path:'profile.cache',message:'A deliberately long recovery diagnostic remains readable without changing profile data.'}],
    };
  },
  async ready(frame) { await frame.waitForFunction(() => document.querySelectorAll('#profile-runtime dd').length === 3); },
};
