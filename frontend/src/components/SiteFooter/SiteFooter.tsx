import styles from './SiteFooter.module.css';

/**
 * The foot of every shell's main column: the licence notices of the third-party software and font
 * the dashboard ships (`/third-party-notices`, a plain-text route, so a plain link). The design
 * document places no notices link; this is the F.4 review's choice (finding U1).
 */
export function SiteFooter() {
  return (
    <footer className={styles['footer']}>
      <a href="/third-party-notices">Third-party notices</a>
    </footer>
  );
}
