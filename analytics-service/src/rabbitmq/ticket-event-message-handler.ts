import { Inject, Injectable, Logger, Optional } from '@nestjs/common';
import { Channel, ConsumeMessage } from 'amqplib';
import { TicketSalesService } from '../ticket-sales/ticket-sales.service';
import { TicketPurchasedEvent } from '../ticket-sales/ticket-purchased.event';
import { TicketCancelledEvent } from '../ticket-sales/ticket-cancelled.event';

export type Sleep = (ms: number) => Promise<void>;

/** Optional provider replacing the retry wait; only tests supply one. */
export const TICKET_EVENT_SLEEP = Symbol('TICKET_EVENT_SLEEP');

const BASE_DELAY_MS = 1_000;
const MAX_DELAY_MS = 60_000;

const realSleep: Sleep = (ms) =>
  new Promise((resolve) => setTimeout(resolve, ms));

/**
 * A Postgres error about the data itself (SQLSTATE class 22, data exception, or 23, integrity
 * constraint violation): the same message will fail the same way every time. Drizzle wraps
 * driver errors, so the cause chain is searched.
 */
function isDataError(error: unknown): boolean {
  for (let e = error, depth = 0; e && depth < 10; depth++) {
    const code = (e as { code?: unknown }).code;
    if (typeof code === 'string' && /^2[23][0-9A-Z]{3}$/.test(code)) {
      return true;
    }
    e = (e as { cause?: unknown }).cause;
  }
  return false;
}

/** Records one delivered ticket event and settles it with the broker. */
@Injectable()
export class TicketEventMessageHandler {
  private readonly logger = new Logger(TicketEventMessageHandler.name);

  constructor(
    private readonly ticketSalesService: TicketSalesService,
    @Optional()
    @Inject(TICKET_EVENT_SLEEP)
    private readonly sleep: Sleep = realSleep,
  ) {}

  async handle(
    channel: Pick<Channel, 'ack' | 'nack'>,
    message: ConsumeMessage | null,
    isActive: () => boolean = () => true,
  ): Promise<void> {
    if (!message) {
      return;
    }
    const routingKey = message.fields.routingKey;
    let record: () => Promise<void>;
    try {
      record = this.recorderFor(routingKey, message.content.toString());
    } catch (error) {
      this.deadLetter(channel, message, error);
      return;
    }

    for (let attempt = 1; ; attempt++) {
      try {
        await record();
        break;
      } catch (error) {
        if (isDataError(error)) {
          this.deadLetter(channel, message, error);
          return;
        }
        const delay = Math.min(
          MAX_DELAY_MS,
          BASE_DELAY_MS * 2 ** Math.min(attempt - 1, 16),
        );
        this.logger.warn(
          `Failed to record ${routingKey} (attempt ${attempt}), retrying in ${delay} ms: ${String(error)}`,
        );
        await this.sleep(delay);
        if (!isActive()) {
          // Shutting down, or the channel closed: leave the message unsettled. The broker
          // redelivers it, still first in the queue, to whoever consumes next.
          return;
        }
      }
    }
    channel.ack(message);
  }

  /** Throws for a message no retry can fix: unknown routing key, or a payload that is not JSON. */
  private recorderFor(
    routingKey: string,
    content: string,
  ): () => Promise<void> {
    switch (routingKey) {
      case 'ticket.purchased': {
        const event = JSON.parse(content) as TicketPurchasedEvent;
        return () => this.ticketSalesService.recordSale(event);
      }
      case 'ticket.cancelled': {
        const event = JSON.parse(content) as TicketCancelledEvent;
        return () => this.ticketSalesService.recordCancellation(event);
      }
      default:
        throw new Error(`Unknown routing key ${routingKey}`);
    }
  }

  /**
   * nack without requeue: the queue's dead-letter settings move the message to the DLQ
   * (see RabbitMqConsumerService), with the broker's x-death header recording where it came
   * from. The reason only goes to the log, since nack cannot carry it.
   */
  private deadLetter(
    channel: Pick<Channel, 'nack'>,
    message: ConsumeMessage,
    error: unknown,
  ): void {
    this.logger.error(
      `Dead-lettering ${message.fields.routingKey} message: ${String(error)}`,
    );
    channel.nack(message, false, false);
  }
}
