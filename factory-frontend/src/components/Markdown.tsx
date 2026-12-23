import ReactMarkdown from "react-markdown";

/**
 * Markdown written by people or agents (untrusted): raw HTML is not rendered, links open apart and tell the
 * destination nothing about the factory.
 */
export function Markdown({ text, className = "" }: { text: string; className?: string }) {
  return (
    <div className={`markdown flex flex-col gap-2 break-words ${className}`}>
      <ReactMarkdown skipHtml components={{
        a: ({ href, children }) => <a href={href} target="_blank" rel="noreferrer noopener" className="underline">{children}</a>,
        ul: ({ children }) => <ul className="list-disc pl-5">{children}</ul>,
        ol: ({ children }) => <ol className="list-decimal pl-5">{children}</ol>,
        code: ({ children }) => <code className="rounded bg-muted px-1 font-mono text-xs">{children}</code>,
        pre: ({ children }) => <pre className="overflow-auto rounded-md bg-muted p-2 text-xs">{children}</pre>,
        h1: ({ children }) => <h3 className="font-semibold">{children}</h3>,
        h2: ({ children }) => <h3 className="font-semibold">{children}</h3>,
        h3: ({ children }) => <h4 className="font-medium">{children}</h4>,
      }}>{text}</ReactMarkdown>
    </div>
  );
}
