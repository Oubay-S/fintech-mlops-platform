import { useId } from "react";
// Logo : « f » en blocs (arc + marches), dégradé lilas vers indigo. Remplacer par votre fichier vectoriel si vous l'avez.
export function Mark({ size = 28 }: { size?: number }) {
  const id = useId();
  return (
    <svg width={size * 0.9} height={size} viewBox="0 0 52 58" aria-hidden="true">
      <defs><linearGradient id={id} x1="0" y1="0" x2="0" y2="1"><stop offset="0" stopColor="#CFC8EE" /><stop offset="1" stopColor="#3F3585" /></linearGradient></defs>
      <path fill={`url(#${id})`} d="M0 58V20A20 20 0 0 1 20 0H52V14H24A8 8 0 0 0 16 22V26H42V40H16V58Z" />
    </svg>
  );
}
export const Logo = ({ size = 28 }: { size?: number }) => (
  <span className="inline-flex items-center gap-2.5"><Mark size={size} /><span className="font-display text-[20px] font-bold tracking-tight text-ink">Fintech</span></span>
);
