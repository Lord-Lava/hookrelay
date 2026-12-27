// The words of the homepage's dashboard section and which captures it places
// (components/screens/ConsoleTour.astro). Shown only while src/config/screenshots.ts says so. Each alt
// text says what the desktop and the phone
// capture both show, and each callout what is at its anchor: compare them with the images whenever these change.
import { fact, positioning, ui } from './copy.ts';

export const consoleTour = {
  heading: positioning('A dashboard for the people who run it.', 'dead-letter-when', 'replay-new-cycle'),
  lead: fact('Follow an event to every subscribed endpoint, read each attempt, and replay what was dead-lettered.', 'subscription-fanout', 'cycles', 'replay-new-cycle'),
  label: ui('Dashboard screens'),
  zoom: ui('Open the full-size image'),
  fullSize: ui('Full-size image'),
  close: ui('Close'),
  letters: ['A', 'B', 'C'].map(ui),
  screens: [
    {
      id: 'deliveries',
      tab: ui('Deliveries'),
      alt: fact('The deliveries of a project in a table, each with its status: Delivered, Retry scheduled or Dead-lettered.', 'only-2xx-delivered', 'retried-outcomes', 'dead-letter-when'),
      callouts: [
        { anchor: 'retry', text: fact('A delivery that waits for its next retry, with its last error code.', 'retried-outcomes') },
        { anchor: 'dead-letter', text: fact('A dead-lettered delivery stays in the list, with its error code.', 'dead-letter-when', 'history-lifetime') },
      ],
    },
    {
      id: 'event-fan-out',
      tab: ui('Event'),
      alt: fact('An order.created event: its data, and below it its deliveries to the subscribed endpoints, each with its status.', 'subscription-fanout'),
      callouts: [
        { anchor: 'deliveries', text: fact('One delivery for each endpoint subscribed to the event type.', 'subscription-fanout') },
      ],
    },
    {
      id: 'delivery-replayed',
      tab: ui('Delivery'),
      alt: fact('A delivery that was replayed and then delivered: its status, destination, event, endpoint, cycle and number of attempts.', 'cycles', 'replay-new-cycle'),
      callouts: [
        { anchor: 'cycle', text: fact('Cycle 0 is the original delivery; the replay opened cycle 1.', 'cycles', 'replay-new-cycle') },
        { anchor: 'attempts', text: fact('Every attempt stays listed, with its outcome, status and error code.', 'cycles', 'replay-new-cycle') },
      ],
    },
    {
      id: 'replay-confirm',
      tab: ui('Replay'),
      alt: fact('The confirmation before a dead-lettered delivery is replayed.', 'replay-conditions'),
      callouts: [
        { anchor: 'dialog', text: fact('A replay sends the same webhook-id again, so receivers can recognise it.', 'same-webhook-id') },
      ],
    },
  ],
};
