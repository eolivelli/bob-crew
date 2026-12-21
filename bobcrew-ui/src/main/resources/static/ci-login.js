'use strict';
// CI mode's login: the job's token, from the form or from the link's fragment (#token=..., never sent to a server
// and dropped from the address bar at once), is exchanged for a cookie, then the page goes to the session.

async function logIn(token) {
  const error = document.getElementById('ci-login-error');
  error.hidden = true;
  const response = await fetch('/api/ci/login', {
    method: 'POST',
    headers: { 'X-BobCrew': '1', 'Content-Type': 'application/json' },
    body: JSON.stringify({ token }),
  });
  if (response.ok) {
    location.replace('/');
    return;
  }
  let message = response.status + ' ' + response.statusText;
  try {
    const detail = await response.json();
    if (detail && detail.error) message = detail.error;
  } catch (e) { /* not JSON */ }
  error.textContent = message;
  error.hidden = false;
}

const fragment = new URLSearchParams(location.hash.slice(1));
if (location.hash) history.replaceState(null, '', location.pathname);
if (fragment.get('token')) logIn(fragment.get('token'));

document.getElementById('ci-login-form').addEventListener('submit', (submit) => {
  submit.preventDefault();
  logIn(document.getElementById('ci-token').value);
});
