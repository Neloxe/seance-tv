// Tiré de l’app Mac (src/main/player.ts) : masque l’habillage de YouTube et cadre la vidéo sans ses bandes noires.
(() => {
if (window.seanceReady) return
window.seanceReady = true
/**
 * Ces fonctions sont envoyées sous forme de texte dans la page du lecteur YouTube :
 * elles ne doivent rien utiliser d'extérieur.
 */

                              

                                                                                    

function measureBars(pixels                   , width        , height        )       {
  const lit = (row        )         => {
    let count = 0
    for (let i = row * width * 4; i < (row + 1) * width * 4; i += 4) {
      if (Math.max(pixels[i] , pixels[i + 1] , pixels[i + 2] ) > 24) count++
    }
    return count / width
  }
  let top = 0
  while (top < height / 2 && lit(top) === 0) top++
  let bottom = 0
  while (bottom < height / 2 && lit(height - 1 - bottom) === 0) bottom++
  const edge = (row        )          => row < height / 2 && Math.max(lit(row), lit(row + 1)) > 0.6
  return {
    size: Math.min(top, bottom) / height,
    sharp: Math.abs(top - bottom) <= 2 && (edge(top) || lit(height - 1 - bottom) > 0.6 || lit(height - 2 - bottom) > 0.6)
  }
}

/**
 * Chaque image vote pour la bande qu'elle montre, et les votes s'effacent peu à peu : un carton plein cadre
 * au début ou un insert ne suffit pas à décider pour toute la vidéo. Rend la bande la mieux soutenue, en lignes.
 */
function vote(votes          , row        )         {
  for (let i = 0; i < votes.length; i++) votes[i]  *= 0.98
  votes[row] ++
  // Le bord d'une bande hésite d'une ligne : les voisines comptent ensemble.
  const support = (i        )         => (votes[i - 1] ?? 0) + votes[i]  + (votes[i + 1] ?? 0)
  let best = 0
  for (let i = 1; i < votes.length; i++) {
    const gap = support(i) - support(best)
    if (gap > 1e-9 || (gap > -1e-9 && votes[i]  > votes[best] )) best = i
  }
  return best
}

        

        

/**
 * Agrandit à peine et cale l'image en haut : la bande du bas se perd dans le fondu de la fiche.
 * `bar` : part du cadre, en haut comme en bas. `width` : part de la largeur occupée ; une vidéo 4:3 qui a aussi
 * des bandes en haut et en bas peut d'abord remplir la largeur sans rien perdre.
 */
function framing(bar        , width        )          {
  const zoom = Math.min(1.1 / width, 1 / (1 - 2 * bar))
  const height = (1 - 2 * bar) * zoom
  return { zoom, shift: (height - 1) / 2, bottom: height }
}

/** Masque l'habillage, cadre la vidéo sans ses bandes noires et dit à l'app où finit l'image. */
function adaptPlayer(measure                    , elect             , frame                , hidden        )       {
  const sheet = new CSSStyleSheet()
  sheet.replaceSync(
    `${hidden} { display: none !important }
    video { scale: var(--zoom, 1); translate: 0 var(--shift, 0); transition: scale 0.5s ease-out, translate 0.5s ease-out }`
  )
  document.adoptedStyleSheets.push(sheet)

  // En plein écran, la bande-annonce garde ses proportions, centrée comme un film.
  if (window.seanceWhole) return

  const WIDTH = 48
  const HEIGHT = 180
  // Au-delà du format 2,76:1, ce n'est plus une bande mais un carton ou une scène noire.
  const WIDEST = 32
  const MIN_VOTES = 5
  const canvas = document.createElement('canvas')
  canvas.width = WIDTH
  canvas.height = HEIGHT
  const context = canvas.getContext('2d', { willReadFrequently: true })

  // Retenue pour que la fiche s'ouvre déjà cadrée après l'aperçu.
  const key = `cadre:${location.pathname}`
  const votes           = Array(WIDEST + 1).fill(0)
  let row = Math.min(WIDEST, Number(localStorage.getItem(key)) || 0)
  votes[row] = 2 * MIN_VOTES
  let counted = 0
  let applied = ''

  setInterval(() => {
    const video = document.querySelector('video')
    if (!video || video.readyState < 2 || !video.offsetHeight || document.querySelector('.ad-showing')) return
    if (!video.paused) {
      context.drawImage(video, 0, 0, WIDTH, HEIGHT)
      const { size, sharp } = measure(context.getImageData(0, 0, WIDTH, HEIGHT).data, WIDTH, HEIGHT)
      const seen = Math.round(size * HEIGHT)
      if (sharp && seen <= WIDEST) {
        const best = elect(votes, seen)
        if (++counted >= MIN_VOTES && Math.abs(best - row) > 1) {
          row = best
          localStorage.setItem(key, String(row))
        }
      }
    }
    // Bandes du fichier (une ligne de plus, pour leur bord flou), et celles que le lecteur ajoute autour.
    const inside = row > 1 ? (row + 1) / HEIGHT : 0
    const around = Math.max(0, (innerHeight - video.offsetHeight) / 2)
    const bar = (around + inside * video.offsetHeight) / innerHeight
    const { zoom, shift, bottom } = frame(bar < 0.005 ? 0 : bar, Math.min(1, video.offsetWidth / innerWidth))
    const next = `${zoom} ${shift}`
    if (next === applied) return
    applied = next
    document.documentElement.style.setProperty('--zoom', String(zoom))
    document.documentElement.style.setProperty('--shift', `${shift * 100}vh`)
    Seance.framing(bottom)
  }, 120)
}

adaptPlayer(measureBars, vote, framing, "#player-controls,.ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-watermark,.ytp-large-play-button,.ytp-bezel-text-hide,.ytp-bezel,.ytp-pause-overlay,.ytp-ce-element,.ytp-caption-window-container,.caption-window")
setInterval(() => {
  const video = document.querySelector("video")
  if (!video || video.seance) return
  video.seance = true
  if (!video.paused && video.currentTime > 0) Seance.playing()
  video.addEventListener("playing", () => Seance.playing())
  video.addEventListener("ended", () => Seance.ended())
}, 120)
})()
