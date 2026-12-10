/** A dash for an empty cell or field, read as words by assistive technology ("No description"). */
export function NoValue({ text }: { readonly text: string }) {
  return (
    <>
      <span aria-hidden="true">-</span>
      <span className="visuallyHidden">{text}</span>
    </>
  );
}
