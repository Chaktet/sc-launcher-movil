/* The onboarding WebView already has real controls. Reveal the account or home view
 * once, when the main WebView is first populated, never on resume or tab changes. */
;(function () {
  'use strict'
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)')
  function skip() {
    if (document.hidden || reduced.matches || document.documentElement.hasAttribute('data-sc-still')) return true
    try {
      const setting = localStorage.getItem('scMotion')
      return (setting === null ? localStorage.getItem('winterMotion') : setting) === 'off'
    } catch (e) {
      return false
    }
  }
  if (skip()) return
  const template = document.createElement('template')
  template.innerHTML = `<div class="sc-opening" role="status" aria-atomic="true">
    <div class="sc-opening-panel sc-opening-upper"></div><div class="sc-opening-panel sc-opening-lower"></div>
    <div class="sc-opening-signal">
      <div class="sc-opening-reticle">
        <div class="sc-opening-axis"></div><div class="sc-opening-orbit"></div><div class="sc-opening-dial"></div>
        <img class="sc-opening-seal" fetchpriority="high" src="img/insignia.png" alt="">
      </div>
      <div class="sc-opening-wordmark"><span>SC</span> Launcher</div>
      <div class="sc-opening-beam"></div>
      <div class="sc-opening-label">Iniciando el launcher</div>
    </div>
  </div>`
  const shield = template.content.firstElementChild
  document.body.appendChild(shield)

  function remove() {
    document.removeEventListener('visibilitychange', onVisibility)
    shield.remove()
  }
  function onVisibility() {
    if (document.hidden) remove()
  }
  function reveal() {
    if (!shield.isConnected || skip()) return remove()
    // Establish the starting style even on a warm launch. No network or timer gate.
    const width = shield.clientWidth
    const height = shield.clientHeight
    shield.style.setProperty('--sc-diameter', Math.min(height * .475, width * (height > width ? .7 : .48)) + 'px')
    shield.addEventListener('transitionend', event => {
      if (event.target === shield && event.propertyName === 'visibility') remove()
    })
    shield.addEventListener('transitioncancel', event => {
      if (event.target === shield && event.propertyName === 'visibility') remove()
    })
    shield.setAttribute('aria-hidden', 'true')
    shield.setAttribute('data-ready', '')
  }
  document.addEventListener('visibilitychange', onVisibility)
  document.addEventListener('DOMContentLoaded', () => requestAnimationFrame(reveal), { once: true })
})()
