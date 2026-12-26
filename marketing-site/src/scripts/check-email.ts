// /waitlist/check-email (MW.4): shows the delayed-delivery line when the form's answer said the
// global send budget is exhausted (the fragment #delayed, which holds no address), then removes the
// fragment from the address bar.
if (window.location.hash === '#delayed') {
  const line = document.querySelector<HTMLElement>('[data-delayed]');
  if (line !== null) line.hidden = false;
}
if (window.location.hash !== '') history.replaceState(null, '', `${window.location.pathname}${window.location.search}`);
